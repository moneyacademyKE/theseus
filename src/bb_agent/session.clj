(ns bb-agent.session
  (:refer-clojure :exclude [reset!])
  (:require [babashka.fs :as fs]
            [bb-agent.aci :as aci]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.workspace :as workspace]
            [bb-agent.redact :as redact]
            [bb-agent.session-ops :as session-ops]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn safe-session-id
  "Lossy filesystem encoding of a session id (paths only; identity travels verbatim)."
  [session-id]
  (let [s (str/replace (str (or session-id "")) #"[^A-Za-z0-9._-]" "_")]
    (if (str/blank? s) "default" s)))

(defn same-session?
  "Total identity comparison across the encoding boundary."
  [a b]
  (= (safe-session-id a) (safe-session-id b)))

(defn session-file [session-id]
  (fs/path (config/home) "state" "sessions"
           (str (safe-session-id session-id) ".edn")))

(defn- session-lock-file [session-id]
  (fs/path (config/home) "state" "sessions"
           (str "." (safe-session-id session-id) ".lock")))

(defn metadata-file [session-id]
  (fs/path (config/home) "state" "session-metadata"
           (str (safe-session-id session-id) ".edn")))

(defn metadata-dir []
  (fs/path (config/home) "state" "session-metadata"))

(def ^:private write-private-file! aio/write-private-file!)

(def redact-secrets
  "Replace known secret shapes and runtime-registered literals in s with a
   redaction marker. Delegates to bb-agent.redact."
  redact/redact-secrets)

(def ^:private ^java.util.concurrent.ConcurrentHashMap session-jvm-locks
  (java.util.concurrent.ConcurrentHashMap.))

(defn- session-jvm-lock ^java.util.concurrent.locks.ReentrantLock [path]
  (let [k (str path)]
    (or (.get session-jvm-locks k)
        (let [fresh (java.util.concurrent.locks.ReentrantLock.)]
          (or (.putIfAbsent session-jvm-locks k fresh) fresh)))))

(defn- with-session-lock
  "Serialize both in-process threads (ReentrantLock) and cross-process writers
   (FileChannel lock on a separate .lock file) so the live session .edn file is
   only ever updated by atomic temp-write + fsync + rename (ADR 0103)."
  [session-id f]
  (let [path (session-file session-id)
        lpath (session-lock-file session-id)
        jlock (session-jvm-lock path)]
    (fs/create-dirs (fs/parent path))
    (.lock jlock)
    (try
      (aio/with-file-lock (str lpath) f)
      (finally
        (.unlock jlock)))))

(defn- recover-truncated-turns
  "Salvage complete leading turn maps from a truncated EDN vector string
   (e.g. `[{:a 1} {:b 2} {:c \"cut...`). Returns a vector of recovered maps."
  [raw]
  (let [s (str/triml (str (or raw "")))]
    (if-not (str/starts-with? s "[")
      []
      (let [rdr (java.io.PushbackReader. (java.io.StringReader. (subs s 1)))]
        (loop [acc []]
          (let [item (try (edn/read {:eof ::eof} rdr)
                          (catch Exception _ ::corrupt))]
            (cond
              (or (= ::eof item) (= ::corrupt item)) acc
              (map? item) (recur (conj acc item))
              :else acc)))))))

(declare coerce-edn)

(defn- quarantine-and-recover-locked! [path raw]
  (let [recovered (recover-truncated-turns raw)
        corrupt (str path ".corrupt-" (System/currentTimeMillis))]
    (try
      (write-private-file! corrupt (redact-secrets (str (or raw ""))))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "[session] corrupt-archive write failed: " (.getMessage e))))))
    (when (seq recovered)
      (write-private-file! path (redact-secrets (pr-str (mapv coerce-edn recovered)))))
    (when-not (seq recovered)
      (fs/delete-if-exists path))
    (binding [*out* *err*]
      (println (str "[session] quarantined " path "; salvaged " (count recovered)
                    " leading turn(s); everything after the unreadable byte is gone"
                    " — inspect " corrupt)))
    recovered))

(defn- read-turns-or-recover-locked! [path]
  (if-not (fs/regular-file? path)
    []
    (let [raw (slurp (str path))]
      (if (str/blank? raw)
        []
        (try
          (let [parsed (edn/read-string raw)]
            (if (sequential? parsed) (vec parsed) []))
          (catch Exception _
            (quarantine-and-recover-locked! path raw)))))))

(def ^:private turns-file-cache (atom {}))
(def ^:private max-turns-cache-entries 64)

(defn load-turns [session-id]
  (let [path (session-file session-id)
        p-str (str path)]
    (if (fs/regular-file? path)
      (let [mtime (.toMillis (fs/last-modified-time path))
            sz (fs/size path)
            cached (get @turns-file-cache p-str)]
        (if (and cached (= mtime (:mtime cached)) (= sz (:size cached)))
          (:turns cached)
          (try
            (let [raw (slurp p-str)
                  turns (if (str/blank? raw)
                          []
                          (let [parsed (edn/read-string raw)]
                            (if (sequential? parsed) (vec parsed) [])))]
              (swap! turns-file-cache
                     (fn [m]
                       (assoc (if (>= (count m) max-turns-cache-entries) {} m)
                              p-str {:mtime mtime :size sz :turns turns})))
              turns)
            (catch Exception _
              ;; Re-verify and salvage/quarantine only under the per-session lock
              ;; so a concurrent writer can never be falsely quarantined.
              (with-session-lock session-id #(read-turns-or-recover-locked! path))))))
      [])))

(defn- edn-leaf?
  "True for the scalar types edn/read-string parses with no reader macro.
   Chars, Vars, fns, atoms and Java objects are deliberately absent: pr-str
   renders them as `\\n`, `#'ns/name`, `#function[...]` or `#object[...]`, and
   edn has no dispatch macro for any of them."
  [v]
  (or (nil? v) (boolean? v) (keyword? v) (string? v) (symbol? v) (number? v)))

(defn- coerce-edn
  "Walk v, replacing every value edn cannot read back with its printed text and
   rebuilding containers as plain EDN (a record keeps its fields as a map).

   Strings are never rewritten: text that merely *mentions* #'user/old-p is
   harmless inside a string literal, and touching it would corrupt tool output."
  [v]
  (cond
    (edn-leaf? v) v
    (map? v) (reduce-kv (fn [m k x]
                          (assoc m (if (edn-leaf? k) k (pr-str k)) (coerce-edn x)))
                        {} v)
    (vector? v) (mapv coerce-edn v)
    (set? v) (set (map coerce-edn v))
    (coll? v) (mapv coerce-edn v)
    :else (pr-str v)))

(defn- text-only
  "Last resort: only strings, keywords, nil, vectors and maps survive, so the
   result is EDN by construction. Reached when coerce-edn still fails to read
   back (NaN/Infinity and any type not yet in edn-leaf?). Data stays legible;
   types are allowed to degrade."
  [v]
  (cond
    (keyword? v) v
    (string? v) v
    (nil? v) nil
    (map? v) (reduce-kv (fn [m k x] (assoc m (text-only k) (text-only x))) {} v)
    (coll? v) (mapv text-only v)
    :else (pr-str v)))

(defn- payload-round-trips?
  "The one question a session write must answer before it renames over the live
   file: can edn/read-string return exactly these turns?"
  [payload n]
  (try
    (let [parsed (edn/read-string payload)]
      (and (sequential? parsed) (= (count parsed) n)))
    (catch Exception _ false)))

(defn- publishable-payload
  "The write guard. Produce a payload the next reader can parse, or refuse.

   A session file that no reader could parse used to be quarantined on load, and
   quarantine keeps only the COMPLETE LEADING turns: one raw Var in a
   run_workflow :result silently deleted the turn that carried it plus every
   turn after it (topic 2370, 2026-12-31). The happy path pays one read-back of
   a string it just built; the coercions run only when that check fails."
  [updated]
  (let [n (count updated)
        attempts (lazy-seq
                   (cons (redact-secrets (pr-str updated))
                         (cons (redact-secrets (pr-str (mapv coerce-edn updated)))
                               (list (pr-str (mapv text-only (mapv coerce-edn updated)))))))]
    (or (first (filter #(payload-round-trips? % n) attempts))
        (throw (ex-info "session payload cannot be made EDN-readable; refusing to overwrite"
                        {:turns n})))))

(defn- atomic-mutate-session!
  "Applies (f current-turns) under both a per-path JVM ReentrantLock and an
   exclusive cross-process FileChannel lock on a separate .lock file, then
   publishes the updated EDN via atomic temp-write + fsync + rename. The payload
   is round-trip-checked before the rename, so a malformed value degrades to
   text instead of wedging the session."
  [session-id f]
  (let [path (session-file session-id)]
    (with-session-lock
      session-id
      (fn []
        (let [turns (read-turns-or-recover-locked! path)
              updated (vec (f (vec turns)))
              payload (publishable-payload updated)]
          (write-private-file! path payload)
          updated)))))

(def ^:private tool-result-field-cap 32768)
;; Cap persisted string fields inside :tool/results at 32 KB (losslessly spilled).

(defn- cap-persisted-str
  "Bound an oversized persisted string field at `cap` chars while spilling the
   full untruncated value to `<home>/state/tool-outputs/` (unless it already
   carries an offload pointer) so session.edn stays compact AND lossless (ADR 0115)."
  [session-id tag v cap]
  (if (str/includes? v "(inspect with read_file)")
    (str (subs v 0 cap)
         "\n… [truncated " (- (count v) cap) " chars at persistence]")
    (:text (aci/bounded-with-offload!
            v
            cap
            {:session-id session-id
             :tag tag
             :label (str "… [truncated " (- (count v) cap) " chars at persistence]")
             :strict-cap? true}))))

(def ^:private denial-message-cap 240)

(defn- bounded-denial-message
  "Bound a denial message to `denial-message-cap` chars and mark the cut, so a
   truncated message is never mistaken for a whole one."
  [m]
  (let [s (str (or m ""))]
    (if (> (count s) denial-message-cap)
      (str (subs s 0 denial-message-cap) "…")
      s)))

(defn- denial-keys
  "The keys a tool result must keep through slimming, compaction and
   persistence: on a :denied result the denial source, its rule/category/reason,
   and the message explaining the refusal.

   A denial whose source and message are dropped is unreadable — the operator
   sees a refusal with no explanation of which rule fired. A missing source is
   recorded as :unknown and a missing message is synthesised from the status,
   never left nil or blank."
  [r]
  (let [status (:status r)]
    (if (= :denied status)
      (let [source (if (some? (:denial/source r)) (:denial/source r) :unknown)
            label (if (keyword? source) (name source) (str source))
            msg (if (str/blank? (str (:error/message r "")))
                  (str "Tool " (or (:tool/name r) "unknown")
                       " was denied (source: " label ").")
                  (:error/message r))]
        (cond-> {:denial/source source
                 :error/message (bounded-denial-message msg)}
          (some? (:denial/rule r)) (assoc :denial/rule (bounded-denial-message (:denial/rule r)))
          (some? (:denial/category r)) (assoc :denial/category (str (:denial/category r)))
          (some? (:denial/reason r)) (assoc :denial/reason (bounded-denial-message (:denial/reason r)))))
      (if (some? (:denial/source r))
        {:denial/source (:denial/source r)}
        {}))))

(defn- cap-tool-results
  "Turn -> turn with over-long string/collection fields in :tool/results bounded
   to tool-result-field-cap and the whole vector bounded to 128 KB (ADR 0270).

   Denial keys are re-applied after the budget cap: the spill path replaces a
   result map wholesale, so a :denied result that spilled would otherwise come
   back with a nil :denial/source and no :error/message."
  [session-id turn]
  (let [results (mapv (fn [r] (merge r (denial-keys r))) (vec (or (:tool/results turn) [])))
        preserved (mapv denial-keys results)
        capped (->> results
                    (mapv (fn [r]
                            (into {}
                                  (map (fn [[k v]]
                                         (cond
                                           (and (string? v) (> (count v) tool-result-field-cap))
                                           [k (cap-persisted-str session-id (str "session_res_" (name k)) v tool-result-field-cap)]

                                           (and (coll? v) (> (count (pr-str v)) tool-result-field-cap))
                                           [k {:truncated? true
                                               :preview (cap-persisted-str session-id (str "session_res_" (name k))
                                                                           (pr-str v) tool-result-field-cap)}]

                                           :else [k v])))
                                  r)))
                    (session-ops/cap-turn-results-budget session-id))]
    (assoc turn :tool/results
           (vec (map-indexed (fn [i r]
                               (let [extra (get preserved i)]
                                 (if (seq extra) (merge r extra) r)))
                             capped)))))

(def ^:private tool-request-arg-cap 4096)

(defn- cap-tool-requests
  "Turn -> turn with over-long string arg values in :tool/requests capped
   at tool-request-arg-cap and losslessly spilled to disk so giant
   write_file/edit_file bodies don't bloat session.edn (ADR 0112, ADR 0115)."
  [session-id turn]
  (if-not (seq (:tool/requests turn))
    turn
    (update turn :tool/requests
            (fn [reqs]
              (mapv (fn [r]
                      (if (map? (:tool/args r))
                        (update r :tool/args
                                (fn [args]
                                  (into {}
                                        (map (fn [[k v]]
                                               (if (and (string? v) (> (count v) tool-request-arg-cap))
                                                 [k (cap-persisted-str session-id (str "session_req_" (name k)) v tool-request-arg-cap)]
                                                 [k v])))
                                        args)))
                        r))
                    reqs)))))

(def ^:private slim-text-cap 16384)
(def ^:private auto-slim-uncompacted-threshold 10)
(def ^:private auto-slim-keep-full 5)

(defn- cap-slim-text [s]
  (if (and (string? s) (> (count s) slim-text-cap))
    (str (subs s 0 slim-text-cap) "\n… [slimmed " (- (count s) slim-text-cap) " chars; full turn in archive]")
    s))

(defn- turn-richness
  "How much of a turn survives persistence: tool requests, then results, then
   total keys. Decides which copy of a duplicated turn wins."
  [turn]
  [(count (or (:tool/requests turn) []))
   (count (or (:tool/results turn) []))
   (count turn)])

(defn- richer-turn
  "The copy of a duplicated turn that carries more: an archive copy has capped
   :tool/results, so whole-map equality cannot decide which one is real."
  [a b]
  (if (neg? (compare (turn-richness a) (turn-richness b))) b a))

(defn- merge-by-start
  "Collapse turns sharing a :turn/started-at-ms into the first one's slot,
   keeping the richer copy. A turn's identity is its start time — not whole-map
   equality, which flagged survivors as missing when a capped :tool/results
   differed (msg 3170). Turns with no start (command turns) have no identity
   and are never collapsed."
  [turns]
  (let [{:keys [out]}
        (reduce (fn [{:keys [out idx]} t]
                  (let [s (:turn/started-at-ms t)]
                    (if (nil? s)
                      {:out (conj out t) :idx idx}
                      (if-let [i (get idx s)]
                        {:out (assoc out i (richer-turn (nth out i) t)) :idx idx}
                        {:out (conj out t) :idx (assoc idx s (count out))}))))
                {:out [] :idx {}} turns)]
    out))

(defn dedupe-turns-by-start!
  "Collapse duplicate turns already in a session file; append-turn! guards the
   same seam so duplicates never land in the first place."
  [session-id]
  (atomic-mutate-session! session-id merge-by-start))

(declare compact-session-file!)

(defn append-turn! [session-id turn]
  (let [prov (or (:turn/provenance turn) (session-ops/extract-turn-provenance turn))
        bounded (->> (assoc turn :turn/provenance prov)
                     (cap-tool-results session-id)
                     (cap-tool-requests session-id))
        updated (atomic-mutate-session! session-id #(merge-by-start (conj % bounded)))
        uncompacted (count (remove :session/compacted? updated))]
    (when (and (>= uncompacted auto-slim-uncompacted-threshold)
               (> (count updated) auto-slim-keep-full))
      (try (compact-session-file! session-id {:keep-full auto-slim-keep-full})
           (catch Exception e
             (binding [*out* *err*]
               (println (str "[session] auto-slim failed for " session-id ": " (.getMessage e)))))))
    updated))

(defn drop-last-turn!
  "Remove the newest turn from a session's history — the edit-retry
  seam. The re-run appends its own turn afterwards, so an edit shows
  exactly one replacement, never a duplicate. Atomic on the same lock
  append-turn! rides; a session that is somehow already empty is a
  no-op, not an error."
  [session-id]
  (atomic-mutate-session! session-id #(if (seq %) (pop %) %)))

(defn save-turns! [session-id turns]
  (atomic-mutate-session! session-id (constantly (vec turns))))

(defn slim-old-turn
  "Shrink an older persisted turn while keeping conversation text (capped at 16 KB),
   compact provenance, telemetry, and tool-call outcomes intact. Idempotent."
  [turn]
  (if-not (map? turn)
    turn
    (-> turn
        (dissoc :tool/requests)
        (assoc :session/compacted? true)
        (cond-> (string? (:user/input turn)) (update :user/input cap-slim-text)
                (string? (:assistant/final turn)) (update :assistant/final cap-slim-text))
        (update :tool/results
                (fn [rs]
                  (mapv (fn [r]
                          (cond-> {:tool/name (:tool/name r)
                                   :status (:status r)}
                            (= :error (:status r))
                            (assoc :error/message
                                   (let [m (str (or (:error/message r) ""))]
                                     (subs m 0 (min 160 (count m)))))
                            (= :denied (:status r))
                            (merge (denial-keys r))))
                        (or rs [])))))))

(defn- append-edn-jsonl!
  "Append EDN values one-per-line without reading the existing archive into RAM
   (prevents O(N^2) StringBuilder OOM on repeated compactions, ADR 0267)."
  [path items]
  (when (seq items)
    (fs/create-dirs (fs/parent path))
    (let [sb (StringBuilder.)]
      (doseq [item items]
        (.append sb (pr-str item))
        (.append sb \newline))
      (spit (str path) (.toString sb) :append true))
    (try (fs/set-posix-file-permissions path "rw-------") (catch Exception _ nil))))

(defn compact-session-file!
  "Idempotently archive uncompacted older turns of `session-id` beyond `keep-full`
   (default 5) via O(delta) append-only state/sessions/archive/<id>.edn.jsonl and
   slim them in the hot session file.

   ONE locked read-modify-write (bd-4efa). Before this, append-turn! ran
   compact-session-file! AFTER atomic-mutate-session! had released the lock, then
   rebuilt the whole file from a snapshot taken through the unlocked,
   mtime+size-cached load-turns and wrote it back with save-turns!, whose
   constantly function discards whatever the re-read finds. Any turn append-turn!
   published inside that window left the hot file and never reached the archive
   either: gone from both, with no recovery path. That is the v187 flake, and in
   production any cron or auto-resume append racing the poller on a session past
   auto-slim-uncompacted-threshold turns.

   Only the *-locked! helpers may run in here: with-session-lock is reentrant for
   its JVM lock, but aio/with-file-lock takes a fresh FileChannel, so re-entering
   it through load-turns, save-turns! or atomic-mutate-session! would block on an
   overlapping file lock.

   The archive append deliberately PRECEDES the hot rewrite. Crashing between the
   two duplicates an archived turn, which merge-by-start collapses, instead of
   destroying one — the failure being fixed here."
  ([session-id] (compact-session-file! session-id {}))
  ([session-id {:keys [keep-full] :or {keep-full 5}}]
   (with-session-lock session-id
     (fn []
       (let [p (session-file session-id)]
         (if-not (fs/regular-file? p)
           {:compacted? false :before-bytes 0 :after-bytes 0}
           (let [before (fs/size p)
                 turns (read-turns-or-recover-locked! p)
             n (count turns)
             keep-n (max 1 (long keep-full))]
         (if (<= n keep-n)
           {:compacted? false :before-bytes before :after-bytes before}
           (let [split-idx (- n keep-n)
                 old-turns (subvec turns 0 split-idx)
                 fresh-old (vec (remove :session/compacted? old-turns))
                 hot-turns (subvec turns split-idx)]
             (if (empty? fresh-old)
               {:compacted? false :before-bytes before :after-bytes before :archived-turns 0}
               (let [arch-dir (fs/path (fs/parent p) "archive")
                     arch-file (fs/path arch-dir (str (safe-session-id session-id) ".edn.jsonl"))
                     updated (into (mapv slim-old-turn old-turns) hot-turns)]
                 (append-edn-jsonl! arch-file fresh-old)
                 (write-private-file! p (publishable-payload updated))
                 (swap! turns-file-cache dissoc (str p))
                 {:compacted? true
                  :session-id session-id
                  :archived-turns (count fresh-old)
                  :before-bytes before
                  :after-bytes (fs/size p)})))))))))))

(def ^:private metadata-file-cache
  "Bounded per-file (mtime, size) cache for session metadata EDN maps (ADR 0116).
   Keyed by absolute path string; corrupt/unreadable files are never cached."
  (atom {}))

(def ^:private max-metadata-cache-entries 512)

(defn- read-metadata-file [path]
  (let [f (java.io.File. (str path))]
    (when (.isFile f)
      (let [p (.getPath f)
            mtime (.lastModified f)
            sz (.length f)
            cached (get @metadata-file-cache p)]
        (if (and cached (= mtime (:mtime cached)) (= sz (:size cached)))
          (:value cached)
          (try
            (let [v (edn/read-string (slurp p))]
              (when (map? v)
                (swap! metadata-file-cache
                       (fn [m]
                         (let [m* (if (>= (count m) max-metadata-cache-entries) {} m)]
                           (assoc m* p {:mtime mtime :size sz :value v}))))
                v))
            (catch Exception e
              (binding [*out* *err*]
                (println (str "[session] metadata read failed for " path ": " (.getMessage e))))
              nil)))))))

(defn load-metadata [session-id]
  (read-metadata-file (metadata-file session-id)))

(defn save-metadata! [session-id metadata]
  (let [path (metadata-file session-id)
        p (str path)]
    (write-private-file! path (pr-str metadata))
    (let [f (java.io.File. p)]
      (when (and (map? metadata) (.isFile f))
        (swap! metadata-file-cache
               (fn [m]
                 (let [m* (if (>= (count m) max-metadata-cache-entries) {} m)]
                   (assoc m* p {:mtime (.lastModified f)
                                :size (.length f)
                                :value metadata}))))))
    metadata))

(defn touch-metadata! [session-id cfg]
  (let [now (str (java.time.Instant/now))
        existing (load-metadata session-id)
        metadata (merge {:session/id session-id
                         :created/at now}
                        existing
                        {:cwd (workspace/default-workspace {:cwd (or (:cwd existing) (:cwd cfg))})
                         :provider (:provider cfg)
                         :model (:model cfg)
                         :updated/at now})]
    (save-metadata! session-id metadata)))

(defn list-metadata []
  (let [dir (java.io.File. (str (metadata-dir)))]
    (if (.isDirectory dir)
      (if-let [files (.listFiles dir)]
        (->> files
             (keep (fn [^java.io.File f]
                     (when (and (.isFile f) (str/ends-with? (.getName f) ".edn"))
                       (read-metadata-file f))))
             (sort-by (comp str :updated/at))
             reverse
             vec)
        [])
      [])))

(defn set-cwd! [session-id cwd]
  (let [path (fs/canonicalize cwd)]
    (when-not (fs/directory? path)
      (throw (ex-info (str "Not a directory: " cwd) {:cwd cwd})))
    (save-metadata! session-id
                    (merge {:session/id session-id
                            :created/at (str (java.time.Instant/now))}
                           (load-metadata session-id)
                           {:cwd (str path)
                            :updated/at (str (java.time.Instant/now))}))))

(defn load-turn-range
  "Load an inclusive slice [from-idx..to-idx] of persisted turns for session-id,
   each annotated with its 0-based :turn/index for provenance drill-down."
  [session-id from-idx to-idx]
  (let [turns (vec (load-turns session-id))
        n (count turns)
        start (max 0 (long (or from-idx 0)))
        end (min (dec n) (long (or to-idx (dec n))))]
    (if (or (zero? n) (> start end))
      []
      (mapv (fn [idx] (assoc (nth turns idx) :turn/index idx))
            (range start (inc end))))))

(defn- search-dialogue [turns query from to limit]
  (let [end (min (dec (count turns)) (or to Long/MAX_VALUE))
        lower #(.toLowerCase (str %) java.util.Locale/ROOT)
        needle (lower query)
        matches (into []
                      (comp (map #(assoc (nth turns %) :turn/index %))
                            (filter (fn [turn]
                                      (some #(str/includes? (lower %) needle)
                                            [(:user/input turn) (:assistant/final turn)])))
                            (take (inc limit)))
                      (range from (inc end)))]
    (if (> (count matches) limit)
      {:turns (pop matches) :next-from (inc (:turn/index (nth matches (dec limit))))}
      {:turns matches})))

(defn search-turns
  "Return up to limit persisted dialogue matches in ascending turn order,
   plus the next inclusive index if another match exists. Does not search
   tool results or separate offload files."
  [session-id query from to limit]
  (search-dialogue (load-turns session-id) query from to limit))

(defn dialogue-session-ids
  "Enumerate [label id] pairs from regular transcript files. The pattern must
   match the full session id and capture its display label in group one."
  [id-pattern]
  (let [dir (fs/parent (session-file "default"))]
    (when (fs/exists? dir)
      (->> (fs/list-dir dir)
           (keep (fn [path]
                   (let [filename (fs/file-name path)]
                     (when (str/ends-with? filename ".edn")
                       (let [id (subs filename 0 (- (count filename) 4))]
                         (when-let [[_ label] (re-matches id-pattern id)]
                           (when (fs/regular-file? path {:nofollow-links true})
                             [label id])))))))
           (sort-by first)))))

(defn dialogue-page
  "Inspect persisted dialogue without recovering or writing session state.
   Missing files yield nil. A nil offset selects the tail (or starts search at 0)."
  [session-id {:keys [from limit query]}]
  (let [path (session-file session-id)]
    (when (fs/regular-file? path)
      (let [turns (edn/read-string (slurp (str path)))
            _ (when-not (and (vector? turns) (every? map? turns))
                (throw (ex-info "Invalid session history" {})))
            n (count turns)
            start (or from (if query 0 (max 0 (- n limit))))
            end (min n (+' start limit))
            page (if query
                   (search-dialogue turns query start nil limit)
                   (cond-> {:turns (mapv #(assoc (nth turns %) :turn/index %) (range start end))}
                     (< end n) (assoc :next-from end)))]
        (assoc page :total-turns n
               :turns (mapv #(select-keys % [:turn/index :user/input :assistant/final])
                            (:turns page)))))))

(defn reset!
  "Archive the session's turn history: the file moves aside with a
   timestamp suffix, never deleted. Clears any compaction checkpoint so the
   next turn starts genuinely fresh.

   ONE locked critical section, the same seam bd-4efa closed for
   append-turn!/compact-session-file!. Before this, /new, /reset, the ACP delete
   and workflow child cleanup renamed the hot file while an append or a
   compaction held a snapshot of it, and that writer's atomic temp-write +
   rename landed AFTER the move: the reset was silently undone, the pre-reset
   history was back on the hot path, and the turn appended inside the window
   sat in a file nobody considered live. Callers cannot see the difference
   between a reset that stuck and one that was overwritten, which is what makes
   it a destroy bug rather than a flake."
  [session-id]
  (with-session-lock session-id
    (fn []
      (let [f (session-file session-id)
            ckpt (fs/path (config/home) "state" "session-compaction"
                          (str (safe-session-id session-id) ".edn"))]
        (fs/delete-if-exists ckpt)
        (when (fs/exists? f)
          (fs/move f (fs/path (str f ".archived-" (System/currentTimeMillis))))
          ;; The cache is keyed by path with mtime+size; a moved-aside file has no
          ;; entry worth keeping, and a stale one is how an old snapshot gets
          ;; handed back as current after the path is recreated.
          (swap! turns-file-cache dissoc (str f))
          true)))))
