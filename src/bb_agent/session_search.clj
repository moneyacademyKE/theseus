(ns bb-agent.session-search
  "Fast, secret-redacted cross-session transcript search (v2.17.0, ADR 0218).

   Scans `<home>/state/sessions/*.edn` in mtime-descending order using a raw
   substring pre-filter before EDN parsing, bounded by `max-file-bytes` and a
   hard wall-clock deadline so mega-logs never stall or OOM."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blood-session-search :as blood-ss]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [bb-agent.session-journal :as journal]
            [bb-agent.tool.common :as common]
            [bb-agent.topic-context :as topic-ctx]
            [clojure.edn :as edn]
            [clojure.string :as str])
  (:import (java.io FileInputStream FileOutputStream)
           (java.nio.charset StandardCharsets)
           (java.security MessageDigest)
           (java.util.zip GZIPInputStream GZIPOutputStream)))

(def ^:private default-limit 10)
(def ^:private max-limit 50)
(def ^:private default-max-file-bytes (* 12 1024 1024))
(def ^:private default-deadline-ms 1500)
(def ^:private max-snippet-chars 180)

(defn- default-sessions-dir []
  (fs/path (config/home) "state" "sessions"))

(defn- query-terms [q]
  (->> (str/split (str/lower-case (str/trim (str (or q "")))) #"\s+")
       (remove str/blank?)
       distinct
       vec))

(defn- matches-all-terms? [lower-text terms]
  (and (seq terms)
       (every? #(str/includes? lower-text %) terms)))

(defn- excerpt-around [text terms]
  (let [clean (-> (session/redact-secrets (str (or text "")))
                  (str/replace #"\s+" " ")
                  str/trim)
        lc (str/lower-case clean)
        pos (or (some #(str/index-of lc %) terms) 0)
        len (count clean)]
    (if (<= len max-snippet-chars)
      clean
      (let [half (quot max-snippet-chars 2)
            start (max 0 (min (- len max-snippet-chars) (- pos half)))
            end (min len (+ start max-snippet-chars))]
        (str (when (pos? start) "…")
             (subs clean start end)
             (when (< end len) "…"))))))

(defn- session-turns [parsed]
  (cond
    (vector? parsed) parsed
    (map? parsed) (or (:turns parsed) (:history parsed) [])
    :else []))

(defn- search-parsed-turns [sid turns terms role-filter]
  (let [want-user? (#{:any :user} role-filter)
        want-asst? (#{:any :assistant} role-filter)]
    (reduce-kv
     (fn [acc idx turn]
       (if-not (map? turn)
         acc
         (let [u (when want-user? (:user/input turn))
               a (when want-asst? (:assistant/final turn))
               ts (or (:created/at turn) (:ts turn))]
           (cond-> acc
             (and (string? u) (matches-all-terms? (str/lower-case u) terms))
             (conj {:session/id sid :turn/index idx :role :user
                    :created/at ts :snippet (excerpt-around u terms)})

             (and (string? a) (matches-all-terms? (str/lower-case a) terms))
             (conj {:session/id sid :turn/index idx :role :assistant
                    :created/at ts :snippet (excerpt-around a terms)})))))
     []
     (vec turns))))

(defn- search-archive-jsonl
  "Fall-through search over `state/sessions/archive/*.edn.jsonl` when hot
   session files do not fill `cap`. Respects `deadline` and `pfx`."
  [dir pfx terms role-kw room deadline]
  (let [arch-dir (fs/path dir "archive")]
    (if (or (<= room 0) (not (fs/directory? arch-dir)))
      []
      (let [files (->> (fs/glob arch-dir "*.edn.jsonl")
                       (filter (fn [p]
                                 (let [nm (str/lower-case (str (fs/file-name p)))]
                                   (or (nil? pfx) (str/starts-with? nm pfx)))))
                       (sort-by #(- (try (.toMillis (fs/last-modified-time %)) (catch Exception _ 0)))))]
        (loop [rem files hits []]
          (if (or (empty? rem) (>= (count hits) room) (> (System/nanoTime) deadline))
            (vec (take room hits))
            (let [f (first rem)
                  sid (str/replace (str (fs/file-name f)) #"\.edn\.jsonl$" "")
                  lines (try (str/split-lines (slurp (str f))) (catch Exception _ []))
                  found (keep-indexed
                         (fn [_idx line]
                           (when (and (not (str/blank? line))
                                      (matches-all-terms? (str/lower-case line) terms))
                             (let [t (try (edn/read-string line) (catch Exception _e ::parse-err))]
                               (when (map? t)
                                 (first (search-parsed-turns (str sid " [archive]") [t] terms role-kw))))))
                         (rseq (vec lines)))]
              (recur (rest rem) (into hits (take (- room (count hits)) found))))))))))

(defn- search-sessions-blood
  "Fast-path using native `blood-session-search` to pre-filter matching `.edn`
   files in mtime-descending order before EDN-parsing only the candidate hits.
   Returns nil when native search is unavailable or fails so caller falls back."
  [dir query files terms role-kw cap max-bytes deadline deadline-ms pfx include-archive? blood-opts]
  (when (blood-ss/available? blood-opts)
    (let [{:keys [eligible skipped-large]}
          (reduce (fn [acc f]
                    (let [sz (try (long (fs/size f)) (catch Exception _e 0))]
                      (if (> sz max-bytes)
                        (update acc :skipped-large inc)
                        (update acc :eligible inc))))
                  {:eligible 0 :skipped-large 0}
                  files)]
      (if (zero? eligible)
        {:query (str query) :count 0 :files-scanned 0
         :skipped-large skipped-large :skipped-corrupt 0
         :timed-out? false :hits []}
        (let [cand-limit (if (= role-kw :any) (max 50 (* 4 cap)) 500)
              res (blood-ss/search! (str dir) (str query)
                                    (merge blood-opts
                                           {:limit cand-limit
                                            :prefix pfx
                                            :max-bytes max-bytes
                                            :sort :mtime
                                            :timeout-ms (long (or deadline-ms default-deadline-ms))}))]
          (when (:ok? res)
            (loop [rem (:hits res)
                   hits []
                   skipped-corrupt 0
                   timed-out? false]
              (cond
                (or (empty? rem) (>= (count hits) cap))
                (let [arch-hits (if (and include-archive? (< (count hits) cap) (<= (System/nanoTime) deadline))
                                  (search-archive-jsonl dir pfx terms role-kw (- cap (count hits)) deadline)
                                  [])
                      all-hits (vec (take cap (into hits arch-hits)))]
                  {:query (str query) :count (count all-hits) :files-scanned eligible
                   :skipped-large skipped-large :skipped-corrupt skipped-corrupt
                   :timed-out? timed-out? :hits all-hits})

                (> (System/nanoTime) deadline)
                {:query (str query) :count (count hits) :files-scanned eligible
                 :skipped-large skipped-large :skipped-corrupt skipped-corrupt
                 :timed-out? true :hits (vec (take cap hits))}

                :else
                (let [cand (first rem)
                      f (:file cand)
                      raw (try (slurp (str f)) (catch Exception _e ::read-err))]
                  (if (= ::read-err raw)
                    (recur (rest rem) hits (inc skipped-corrupt) timed-out?)
                    (let [parsed (try (edn/read-string raw) (catch Exception _e ::edn-err))]
                      (if (= ::edn-err parsed)
                        (recur (rest rem) hits (inc skipped-corrupt) timed-out?)
                        (let [sid (or (:session cand) (str/replace (str (fs/file-name f)) #"\.edn$" ""))
                              found (rseq (search-parsed-turns sid (session-turns parsed) terms role-kw))
                              room (- cap (count hits))]
                          (recur (rest rem)
                                 (into hits (take room found))
                                 skipped-corrupt
                                 timed-out?))))))))))))))

(defn search-sessions
  "Search session transcripts under `sessions-dir` (default `<home>/state/sessions`)
   newest-first, falling through to `archive/*.edn.jsonl` when hits < limit.
   Uses native `blood-session-search` as a fast pre-filter when available,
   falling back transparently to pure Babashka otherwise.
   Returns `{:query :count :files-scanned :skipped-large :skipped-corrupt :timed-out? :hits}`."
  ([query] (search-sessions query {}))
  ([query {:keys [sessions-dir session-prefix role limit max-file-bytes deadline-ms include-archive? use-blood? blood-opts]
           :or {include-archive? true use-blood? true}}]
   (let [terms (query-terms query)
         dir (fs/path (or sessions-dir (default-sessions-dir)))
         cap (max 1 (min max-limit (long (or limit default-limit))))
         max-bytes (long (or max-file-bytes default-max-file-bytes))
         deadline (+ (System/nanoTime) (* 1000000 (long (or deadline-ms default-deadline-ms))))
         role-kw (case (some-> role name str/lower-case)
                   "user" :user
                   "assistant" :assistant
                   :any)
         pfx (when (and (string? session-prefix) (not (str/blank? session-prefix)))
               (str/lower-case session-prefix))]
     (if (or (empty? terms) (not (fs/directory? dir)))
       {:query (str (or query "")) :count 0 :files-scanned 0
        :skipped-large 0 :skipped-corrupt 0 :timed-out? false :hits []}
       (let [files (->> (fs/glob dir "*.edn")
                        (filter (fn [p]
                                  (let [nm (str/lower-case (str (fs/file-name p)))]
                                    (and (not (str/starts-with? nm "."))
                                         (or (nil? pfx) (str/starts-with? nm pfx))))))
                        (sort-by (fn [p]
                                   (- (try (.toMillis (fs/last-modified-time p))
                                           (catch Exception _e 0))))))]
         (or (when use-blood?
               (search-sessions-blood dir query files terms role-kw cap max-bytes
                                      deadline deadline-ms pfx include-archive? (or blood-opts {})))
             (loop [rem files
                    hits []
                    scanned 0
                    skipped-large 0
                    skipped-corrupt 0
                    timed-out? false]
               (cond
                 (or (empty? rem) (>= (count hits) cap))
                 (let [arch-hits (if (and include-archive? (< (count hits) cap) (<= (System/nanoTime) deadline))
                                   (search-archive-jsonl dir pfx terms role-kw (- cap (count hits)) deadline)
                                   [])
                       all-hits (vec (take cap (into hits arch-hits)))]
                   {:query (str query) :count (count all-hits) :files-scanned scanned
                    :skipped-large skipped-large :skipped-corrupt skipped-corrupt
                    :timed-out? timed-out? :hits all-hits})

                 (and (pos? scanned) (> (System/nanoTime) deadline))
                 {:query (str query) :count (count hits) :files-scanned scanned
                  :skipped-large skipped-large :skipped-corrupt skipped-corrupt
                  :timed-out? true :hits (vec (take cap hits))}

                 :else
                 (let [f (first rem)
                       sz (try (long (fs/size f)) (catch Exception _e 0))]
                   (if (> sz max-bytes)
                     (recur (rest rem) hits scanned (inc skipped-large) skipped-corrupt timed-out?)
                     (let [raw (try (slurp (str f)) (catch Exception _e ::read-err))]
                       (cond
                         (= ::read-err raw)
                         (recur (rest rem) hits scanned skipped-large (inc skipped-corrupt) timed-out?)

                         (not (matches-all-terms? (str/lower-case raw) terms))
                         (recur (rest rem) hits (inc scanned) skipped-large skipped-corrupt timed-out?)

                         :else
                         (let [parsed (try (edn/read-string raw) (catch Exception _e ::edn-err))]
                           (if (= ::edn-err parsed)
                             (recur (rest rem) hits (inc scanned) skipped-large (inc skipped-corrupt) timed-out?)
                             (let [sid (str/replace (str (fs/file-name f)) #"\.edn$" "")
                                   found (rseq (search-parsed-turns sid (session-turns parsed) terms role-kw))
                                   room (- cap (count hits))]
                               (recur (rest rem)
                                      (into hits (take room found))
                                      (inc scanned)
                                      skipped-large
                                      skipped-corrupt
                                      timed-out?))))))))))))))))

(defn format-hits [{:keys [query count files-scanned skipped-large timed-out? hits]}]
  (str "Session Search for " (pr-str query) " — " count " hit(s) across " files-scanned " session(s)"
       (when (pos? (long (or skipped-large 0))) (str ", " skipped-large " large skipped"))
       (when timed-out? " [deadline reached]")
       (if (empty? hits)
         "\n(no matching turns)"
         (str "\n" (str/join "\n"
                             (map (fn [{:keys [session/id turn/index role snippet]}]
                                    (format "• %s#%d [%s]: %s" id index (name role) snippet))
                                  hits))))))

(defn handle-tool
  "Native `session_search` tool handler wired into `autonomy-wiring/tool-handlers`.

   A session id (injected by `tool/handle-tool-request` on every tool call) keeps
   recall topic-scoped: a Telegram topic session searches its own topic unless
   the caller passes :session_prefix. An explicit prefix always wins, so widening
   the search is a decision rather than an accident."
  [args]
  (let [q (str (or (:query args) ""))]
    (if (str/blank? q)
      (common/error-result "session_search" "session_search requires a non-empty :query" {})
      (let [explicit (or (:session_prefix args) (get args "session_prefix"))
            sid (or (:session/id args) (get args "session/id"))
            scoped (when (str/blank? (str explicit))
                     (topic-ctx/topic-prefix (str sid)))
            res (search-sessions q {:session-prefix (or explicit scoped)
                                    :role (:role args)
                                    :limit (:limit args)})]
        (common/ok-result "session_search"
                          (cond-> (assoc res :output (format-hits res))
                            scoped (assoc :scoped/to scoped)))))))

(defn- gzip-spit! [dest-path ^String content]
  (fs/create-dirs (fs/parent dest-path))
  (with-open [fos (FileOutputStream. (str dest-path))
              gz (GZIPOutputStream. fos)]
    (.write gz (.getBytes content StandardCharsets/UTF_8))))

(def ^:private default-compact-max-bytes (* 8 1024 1024))
(def ^:private default-keep-turns 40)

(defn compact-sessions!
  "Archive oversized session `.edn` files (> `max-file-bytes`, default 8 MB)
   to `state/sessions/archive/<name>.<ts>.edn.gz`, atomically retain the
   newest `keep-turns` (default 40) turns, and clear any stale compaction
   checkpoint so watermarks never drift (ADRs 0224, 0270). Supports `:dry-run? true`."
  ([] (compact-sessions! {}))
  ([{:keys [sessions-dir max-file-bytes keep-turns dry-run? now-ms]}]
   (let [dir (fs/path (or sessions-dir (default-sessions-dir)))
         max-b (long (or max-file-bytes default-compact-max-bytes))
         keep-n (max 1 (long (or keep-turns default-keep-turns)))
         now (long (or now-ms (System/currentTimeMillis)))
         arch-dir (fs/path dir "archive")]
     (if-not (fs/directory? dir)
       {:dry-run? (boolean dry-run?) :candidates 0 :compacted 0 :skipped-corrupt 0
        :bytes-before 0 :bytes-after 0 :archives []}
       (let [oversized (->> (fs/glob dir "*.edn")
                            (remove #(str/starts-with? (str (fs/file-name %)) "."))
                            (filter (fn [p]
                                      (> (try (long (fs/size p)) (catch Exception _e 0)) max-b)))
                            (sort-by str)
                            vec)]
         (reduce
          (fn [acc f]
            (let [sz (try (long (fs/size f)) (catch Exception _e 0))
                  arch-path (str (fs/path arch-dir (str (fs/file-name f) "." now ".gz")))
                  step (fn []
                         (let [raw (try (slurp (str f)) (catch Exception _e ::read-err))
                               parsed (if (= ::read-err raw)
                                        ::corrupt
                                        (try (edn/read-string raw) (catch Exception _e ::corrupt)))]
                           (if (= ::corrupt parsed)
                             ::corrupt
                             (let [turns (vec (session-turns parsed))
                                   trimmed (if (> (count turns) keep-n)
                                             (subvec turns (- (count turns) keep-n))
                                             turns)
                                   next-data (cond
                                               (vector? parsed) trimmed
                                               (map? parsed) (assoc parsed :turns trimmed)
                                               :else trimmed)
                                   next-str (pr-str next-data)
                                   next-bytes (long (alength (.getBytes next-str StandardCharsets/UTF_8)))
                                   sid (str/replace (str (fs/file-name f)) #"\.edn$" "")]
                               (when-not dry-run?
                                 (gzip-spit! arch-path raw)
                                 (aio/write-private-file! (str f) next-str)
                                 ;; Invalidate stale compaction checkpoint when turns are truncated (ADR 0270)
                                 (when (> (count turns) keep-n)
                                   (fs/delete-if-exists (fs/path (config/home) "state" "session-compaction" (str sid ".edn"))))
                                 ;; A wholesale replace can share mtime+size with the file
                                 ;; it replaced, so the cached turns are now a lie.
                                 (journal/evict-turns-cache-path! f))
                               {:bytes next-bytes}))))
                r (if dry-run? (step) (journal/with-session-path-lock f step))]
              (if (= ::corrupt r)
                (update acc :skipped-corrupt inc)
                (cond-> (-> acc
                            (update :candidates inc)
                            (update :bytes-before + sz)
                            (update :bytes-after + (:bytes r)))
                  (not dry-run?) (-> (update :compacted inc)
                                     (update :archives conj arch-path))))))
          {:dry-run? (boolean dry-run?) :candidates 0 :compacted 0 :skipped-corrupt 0
           :bytes-before 0 :bytes-after 0 :archives []}
          oversized))))))

(defn- gzip-slurp [src-path]
  (with-open [fis (FileInputStream. (str src-path))
              gz (GZIPInputStream. fis)]
    (String. (.readAllBytes gz) StandardCharsets/UTF_8)))

(defn- sha256-hex [^String s]
  (let [md (MessageDigest/getInstance "SHA-256")
        bs (.digest md (.getBytes s StandardCharsets/UTF_8))]
    (apply str (map #(format "%02x" (bit-and 0xff (long %))) bs))))

(defn- safe-session-id? [sid]
  (and (string? sid)
       (not (str/blank? sid))
       (not (str/includes? sid "/"))
       (not (str/includes? sid "\\"))
       (not (str/includes? sid ".."))
       (not (str/starts-with? sid "."))))

(defn- scrub-turn [t]
  (if (map? t)
    (cond-> t
      (string? (:user/input t)) (update :user/input session/redact-secrets)
      (string? (:assistant/final t)) (update :assistant/final session/redact-secrets))
    t))

(defn export-session!
  "Freeze a session's turns + optional metadata into a SHA-256-verified,
   secret-redacted GZIP `.edn.gz` teleport bundle (ADR 0228)."
  ([session-id out-path] (export-session! session-id out-path {}))
  ([session-id out-path {:keys [redact? now-ms] :or {redact? true}}]
   (let [sid (str (or session-id ""))
         sfile (fs/path (default-sessions-dir) (str sid ".edn"))
         mfile (fs/path (config/home) "state" "session-metadata" (str sid ".edn"))]
     (cond
       (not (safe-session-id? sid))
       {:ok? false :error "Invalid session-id"}

       (not (fs/regular-file? sfile))
       {:ok? false :error (str "Session not found: " sid)}

       :else
       (let [raw (try (edn/read-string (slurp (str sfile))) (catch Exception _e ::corrupt))]
         (if (= ::corrupt raw)
           {:ok? false :error (str "Corrupt session EDN: " sid)}
           (let [turns (mapv (if redact? scrub-turn identity) (session-turns raw))
                 meta-m (when (fs/regular-file? mfile)
                          (let [m (try (edn/read-string (slurp (str mfile))) (catch Exception _e ::corrupt))]
                            (when (map? m) m)))
                 payload (cond-> {:bundle/version 1
                                  :session/id sid
                                  :exported/at-ms (long (or now-ms (System/currentTimeMillis)))
                                  :turns turns}
                           meta-m (assoc :metadata meta-m))
                 digest (sha256-hex (pr-str payload))
                 envelope {:bundle/sha256 digest :bundle/payload payload}]
             (gzip-spit! out-path (pr-str envelope))
             {:ok? true :session/id sid :path (str out-path)
              :turns (count turns) :sha256 digest})))))))

(defn import-session!
  "Verify SHA-256 integrity of a teleport `.edn.gz` bundle and atomically restore
   its turns and metadata under `as-id` (or original `:session/id`) (ADR 0228)."
  ([bundle-path] (import-session! bundle-path {}))
  ([bundle-path {:keys [as-id overwrite?]}]
   (if-not (fs/regular-file? bundle-path)
     {:ok? false :error (str "Bundle not found: " bundle-path)}
     (let [env (try (edn/read-string (gzip-slurp bundle-path)) (catch Exception _e ::corrupt))]
       (cond
         (or (= ::corrupt env) (not (map? env)) (not (map? (:bundle/payload env))))
         {:ok? false :error "Corrupt or unreadable session teleport bundle"}

         (not= (:bundle/sha256 env) (sha256-hex (pr-str (:bundle/payload env))))
         {:ok? false :reason :checksum-mismatch :error "Bundle SHA-256 checksum mismatch"}

         :else
         (let [payload (:bundle/payload env)
               target-id (str (or as-id (:session/id payload) ""))]
           (if-not (safe-session-id? target-id)
             {:ok? false :error "Invalid target session-id"}
             (let [sfile (fs/path (default-sessions-dir) (str target-id ".edn"))
                   mfile (fs/path (config/home) "state" "session-metadata" (str target-id ".edn"))]
               ;; Existence check, turn write, metadata write and cache eviction all
               ;; inside the shared session lock: a teleport overwrite racing an
               ;; append on the target used to rename a snapshot over the turn that
               ;; append had just published.
               (journal/with-session-path-lock
                sfile
                (fn []
                  (if (and (fs/regular-file? sfile) (not overwrite?))
                    {:ok? false :reason :already-exists :error (str "Session already exists: " target-id " (pass :overwrite? true or :as-id)")}
                    (do
                      (fs/create-dirs (fs/parent sfile))
                      (aio/write-private-file! (str sfile) (pr-str (vec (:turns payload))))
                      (when-let [m (:metadata payload)]
                        (fs/create-dirs (fs/parent mfile))
                        (aio/write-private-file! (str mfile) (pr-str (assoc m :session/id target-id))))
                      (journal/evict-turns-cache-path! sfile)
                      {:ok? true :session/id target-id :turns (count (:turns payload))
                       :metadata? (boolean (:metadata payload))}))))))))))))

(defn -main [& args]
  (let [sub (first args)]
    (cond
      (= sub "compact")
      (let [flags (set (rest args))
            res (compact-sessions! {:dry-run? (contains? flags "--dry-run")})]
        (println (format "Session Compact%s — candidates=%d compacted=%d bytes=%d->%d"
                         (if (:dry-run? res) " (dry-run)" "")
                         (:candidates res) (:compacted res)
                         (:bytes-before res) (:bytes-after res))))

      (= sub "export")
      (let [[sid out] (rest args)]
        (if (or (str/blank? (str sid)) (str/blank? (str out)))
          (do (println "Usage: bb sessions export <session-id> <out.edn.gz>") (System/exit 1))
          (let [res (export-session! sid out)]
            (println (if (:ok? res)
                       (format "Exported %s (%d turns, sha256=%s) -> %s" sid (:turns res) (subs (:sha256 res) 0 12) (:path res))
                       (str "Error: " (:error res))))
            (when-not (:ok? res) (System/exit 1)))))

      (= sub "import")
      (let [rest-a (rest args)
            bundle (first rest-a)
            ow? (boolean (some #{"--overwrite"} rest-a))
            as-idx (.indexOf (vec rest-a) "--as")
            as-id (when (and (not (neg? as-idx)) (< (inc as-idx) (count rest-a)))
                    (nth rest-a (inc as-idx)))]
        (if (str/blank? (str bundle))
          (do (println "Usage: bb sessions import <bundle.edn.gz> [--as <new-id>] [--overwrite]") (System/exit 1))
          (let [res (import-session! bundle {:as-id as-id :overwrite? ow?})]
            (println (if (:ok? res)
                       (format "Imported %s (%d turns)" (:session/id res) (:turns res))
                       (str "Error: " (:error res))))
            (when-not (:ok? res) (System/exit 1)))))

      (or (nil? sub) (= sub "search"))
      (let [rest-args (if (= sub "search") (rest args) args)
            q (first rest-args)]
        (if (str/blank? (str q))
          (do (println "Usage: bb sessions [search <query> | compact [--dry-run] | export <id> <out> | import <file>]") (System/exit 1))
          (println (format-hits (search-sessions q {})))))

      :else
      (do (println "Usage: bb sessions [search <query> | compact [--dry-run] | export <id> <out> | import <file>]") (System/exit 1)))))
