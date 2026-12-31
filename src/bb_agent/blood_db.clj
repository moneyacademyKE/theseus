(ns bb-agent.blood-db
  "Thin Babashka adapter over the native `blooddb` v0.7.0 binary.

  Single-file Format-2 `.bdb` persistence (`<home>/state/theseus.bdb`) with
  automatic revision history, O(1) snapshots, writable agent branches,
  3-way JSON-field merges, native BM25 search, SIMD vectors, and directed
  graph edges — zero new bb.edn dependencies.

  Every call returns one uniform map:
      {:ok? bool :exit int :out str :data parsed-or-nil :err str :bin str}
  A missing binary is a value, not an exception (`:error :binary-missing`)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.walk :as walk]))

(def default-bin "/Users/moe/.local/bin/blooddb")
(def default-timeout-ms 15000)
(def default-lock-timeout-ms 5000)
(def ^:private timeout-exit 124)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOODDB_BIN > default-bin."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env]
   (or (non-blank (:bin opts))
       (non-blank (get env "BLOODDB_BIN"))
       default-bin)))

(defn available?
  ([] (available? {}))
  ([opts]
   (let [b (resolve-bin opts)]
     (boolean (and (fs/regular-file? b) (fs/executable? b))))))

(defn default-db-path []
  (str (fs/path (config/home) "state" "theseus.bdb")))

(defn db-exists?
  ([] (db-exists? (default-db-path)))
  ([db-path] (boolean (and (non-blank db-path) (fs/regular-file? db-path)))))

(defn parse-output
  "Parse single-object JSON or NDJSON (one JSON object per line) eagerly."
  [s]
  (when (non-blank s)
    (let [t (str/trim s)]
      (if (or (str/starts-with? t "{") (str/starts-with? t "["))
        (try
          (let [v (json/parse-string t true)]
            (if (coll? v) (walk/postwalk identity v) v))
          (catch Throwable _
            (let [lines (->> (str/split-lines t) (map str/trim) (remove str/blank?))]
              (try
                (mapv (fn [line]
                        (let [v (json/parse-string line true)]
                          (if (coll? v) (walk/postwalk identity v) v)))
                      lines)
                (catch Throwable _ s)))))
        s))))

(defn parse-ndjson
  "Always return a vector of parsed JSON maps from NDJSON stdout."
  [s]
  (if-not (non-blank s)
    []
    (->> (str/split-lines (str/trim s))
         (map str/trim)
         (remove str/blank?)
         (mapv (fn [line]
                 (let [v (json/parse-string line true)]
                   (if (coll? v) (walk/postwalk identity v) v)))))))

;; --- pure argv builders -----------------------------------------------------

(defn- global-flags [{:keys [lock-timeout-ms durability]
                      :or {lock-timeout-ms default-lock-timeout-ms}}]
  (cond-> []
    durability (into ["--durability" (name durability)])
    (some? lock-timeout-ms) (into ["--lock-timeout-ms" (str lock-timeout-ms)])))

(defn init-args [db-path {:keys [format memory?] :or {format "v2" memory? true} :as opts}]
  (cond-> (into (global-flags opts) ["init" (str db-path) "--format" (str format)])
    memory? (conj "--memory")))

(defn put-args [db-path id value-json {:keys [branch type if-head] :as opts}]
  (cond-> (into (global-flags opts) ["put" (str db-path) (str id) (str value-json)])
    type (into ["--type" (name type)])
    branch (into ["--branch" (str branch)])
    (some? if-head) (into ["--if-head" (str if-head)])))

(defn get-args [db-path id {:keys [raw? branch snapshot rev] :or {raw? true} :as opts}]
  (cond-> (into (global-flags opts) ["get" (str db-path) (str id)])
    raw? (conj "--raw")
    (some? rev) (into ["--rev" (str rev)])
    snapshot (into ["--snapshot" (str snapshot)])
    (and branch (not snapshot)) (into ["--branch" (str branch)])))

(defn delete-args [db-path id {:keys [branch] :as opts}]
  (cond-> (into (global-flags opts) ["delete" (str db-path) (str id)])
    branch (into ["--branch" (str branch)])))

(defn scan-args [db-path {:keys [prefix keys-only? branch snapshot] :as opts}]
  (cond-> (into (global-flags opts) ["scan" (str db-path)])
    keys-only? (conj "--keys")
    prefix (into ["--prefix" (str prefix)])
    snapshot (into ["--snapshot" (str snapshot)])
    (and branch (not snapshot)) (into ["--branch" (str branch)])))

(defn search-args [db-path query {:keys [prefix limit branch snapshot at vector] :as opts}]
  (cond-> (into (global-flags opts) ["search" (str db-path) "--text" (str query)])
    vector (into ["--vector" (if (string? vector) vector (json/generate-string vector))])
    (some? limit) (into ["--limit" (str limit)])
    prefix (into ["--prefix" (str prefix)])
    snapshot (into ["--snapshot" (str snapshot)])
    (and branch (not snapshot)) (into ["--branch" (str branch)])
    (some? at) (into ["--at" (str at)])))

(defn batch-args [db-path {:keys [atomic? branch] :or {atomic? true} :as opts}]
  (cond-> (into (global-flags opts) ["batch" (str db-path)])
    atomic? (conj "--atomic")
    branch (into ["--branch" (str branch)])))

(defn snapshot-args [db-path action name-arg opts]
  (cond-> (into (global-flags opts) ["snapshot" (str db-path) (name action)])
    name-arg (conj (str name-arg))))

(defn branch-args [db-path action name-arg {:keys [from snapshot] :as opts}]
  (cond-> (into (global-flags opts) ["branch" (str db-path) (name action)])
    name-arg (conj (str name-arg))
    from (into ["--from" (str from)])
    snapshot (into ["--snapshot" (str snapshot)])))

(defn diff-args [db-path from to {:keys [values? prefix] :as opts}]
  (cond-> (into (global-flags opts) ["diff" (str db-path)])
    from (conj (str from))
    to (conj (str to))
    values? (conj "--values")
    prefix (into ["--prefix" (str prefix)])))

(defn merge-args [db-path source {:keys [branch json-fields? dry-run? ours? theirs?] :as opts}]
  (cond-> (into (global-flags opts) ["merge" (str db-path) (str source)])
    branch (into ["--branch" (str branch)])
    json-fields? (conj "--json-fields")
    dry-run? (conj "--dry-run")
    ours? (conj "--ours")
    theirs? (conj "--theirs")))

(defn history-args [db-path id opts]
  (into (global-flags opts) ["history" (str db-path) (str id)]))

(defn restore-args [db-path id rev opts]
  (into (global-flags opts) ["restore" (str db-path) (str id) "--rev" (str rev)]))

(defn verify-args [db-path opts]
  (into (global-flags opts) ["verify" (str db-path)]))

;; --- process runner ---------------------------------------------------------

(defn run-cmd!
  "Execute `blooddb` with argv vector. Returns uniform result map."
  ([argv] (run-cmd! argv {}))
  ([argv {:keys [timeout in ndjson?] :or {timeout default-timeout-ms} :as opts}]
   (let [bin (resolve-bin opts)]
     (if-not (and (fs/regular-file? bin) (fs/executable? bin))
       {:ok? false :exit -1 :out "" :data nil :err (str "blooddb binary missing: " bin)
        :error :binary-missing :bin bin}
       (let [proc-opts (cond-> {:out :string :err :string :continue true}
                         (some? in) (assoc :in in))
             proc (apply p/process proc-opts bin argv)
             res (deref proc timeout ::timeout)]
         (if (= res ::timeout)
           (do (p/destroy-tree proc)
               {:ok? false :exit timeout-exit :out "" :data nil :err "blooddb timed out"
                :error :timeout :bin bin})
           (let [{:keys [exit out err]} res
                 ok? (zero? exit)]
             {:ok? ok?
              :exit exit
              :out (or out "")
              :data (when ok? (if ndjson? (parse-ndjson out) (parse-output out)))
              :err (or err "")
              :bin bin})))))))

;; --- high-level operations --------------------------------------------------

(defn init!
  ([db-path] (init! db-path {}))
  ([db-path opts]
   (when-let [parent (fs/parent db-path)]
     (fs/create-dirs parent))
   (run-cmd! (init-args db-path opts) opts)))

(defn ensure-db!
  ([] (ensure-db! (default-db-path) {}))
  ([db-path] (ensure-db! db-path {}))
  ([db-path opts]
   (if (db-exists? db-path)
     {:ok? true :exit 0 :out "" :data {:exists? true} :err "" :bin (resolve-bin opts)}
     (init! db-path opts))))

(defn put!
  ([db-path id doc] (put! db-path id doc {}))
  ([db-path id doc opts]
   (let [ensured (ensure-db! db-path opts)]
     (if-not (:ok? ensured)
       ensured
       (let [payload (if (string? doc) doc (json/generate-string doc))]
         (run-cmd! (put-args db-path id payload opts) opts))))))

(defn get-doc
  ([db-path id] (get-doc db-path id {}))
  ([db-path id opts]
   (if-not (db-exists? db-path)
     {:ok? false :exit 1 :out "" :data nil :err "db does not exist" :error :not-found :bin (resolve-bin opts)}
     (run-cmd! (get-args db-path id opts) opts))))

(defn delete!
  ([db-path id] (delete! db-path id {}))
  ([db-path id opts]
   (run-cmd! (delete-args db-path id opts) opts)))

(defn scan
  ([db-path] (scan db-path {}))
  ([db-path opts]
   (if-not (db-exists? db-path)
     {:ok? true :exit 0 :out "" :data [] :err "" :bin (resolve-bin opts)}
     (run-cmd! (scan-args db-path opts) (assoc opts :ndjson? true)))))

(defn search
  ([db-path query] (search db-path query {}))
  ([db-path query opts]
   (if-not (db-exists? db-path)
     {:ok? true :exit 0 :out "" :data {:hits []} :err "" :bin (resolve-bin opts)}
     (run-cmd! (search-args db-path query opts) opts))))

(defn batch!
  "Execute a seq of batch op maps (e.g. {:op \"put\" :id \"k\" :doc {...}} or {:op \"delete\" :id \"k\"})
  atomically via stdin JSONL."
  ([db-path ops] (batch! db-path ops {}))
  ([db-path ops opts]
   (let [ensured (ensure-db! db-path opts)]
     (if-not (:ok? ensured)
       ensured
       (if (empty? ops)
         {:ok? true :exit 0 :out "" :data [] :err "" :bin (resolve-bin opts)}
         (let [jsonl (str (str/join "\n" (map json/generate-string ops)) "\n")]
           (run-cmd! (batch-args db-path opts) (assoc opts :in jsonl :ndjson? true))))))))

(defn snapshot-create!
  ([db-path snap-name] (snapshot-create! db-path snap-name {}))
  ([db-path snap-name opts]
   (run-cmd! (snapshot-args db-path :create snap-name opts) opts)))

(defn snapshot-list
  ([db-path] (snapshot-list db-path {}))
  ([db-path opts]
   (run-cmd! (snapshot-args db-path :list nil opts) (assoc opts :ndjson? true))))

(defn branch-create!
  ([db-path branch-name] (branch-create! db-path branch-name {}))
  ([db-path branch-name opts]
   (run-cmd! (branch-args db-path :create branch-name opts) opts)))

(defn branch-list
  ([db-path] (branch-list db-path {}))
  ([db-path opts]
   (run-cmd! (branch-args db-path :list nil opts) (assoc opts :ndjson? true))))

(defn diff
  ([db-path from to] (diff db-path from to {}))
  ([db-path from to opts]
   (run-cmd! (diff-args db-path from to opts) opts)))

(defn merge!
  ([db-path source] (merge! db-path source {}))
  ([db-path source opts]
   (run-cmd! (merge-args db-path source opts) opts)))

(defn history
  ([db-path id] (history db-path id {}))
  ([db-path id opts]
   (run-cmd! (history-args db-path id opts) (assoc opts :ndjson? true))))

(defn restore!
  ([db-path id rev] (restore! db-path id rev {}))
  ([db-path id rev opts]
   (run-cmd! (restore-args db-path id rev opts) opts)))

(defn verify
  ([] (verify (default-db-path) {}))
  ([db-path] (verify db-path {}))
  ([db-path opts]
   (run-cmd! (verify-args db-path opts) opts)))

;; --- legacy EDN -> BloodDB migration ----------------------------------------

(defn- memory->doc [idx entry]
  (cond-> {:id (str (:memory/id entry))
           :text (or (:memory/text entry) "")
           :kind (name (or (:memory/kind entry) :raw))
           :order idx}
    (:memory/status entry) (assoc :status (name (:memory/status entry)))
    (some? (:memory/evidence-count entry)) (assoc :evidence_count (long (:memory/evidence-count entry)))
    (:memory/src entry) (assoc :src (if (keyword? (:memory/src entry)) (name (:memory/src entry)) (str (:memory/src entry))))
    (:memory/conf entry) (assoc :conf (if (keyword? (:memory/conf entry)) (name (:memory/conf entry)) (str (:memory/conf entry))))))

(defn- summary->doc [session-id record]
  {:session_id (str (or (:session/id record) session-id))
   :summary (or (:summary record) "")
   :updated_at (long (or (:updated/at record) 0))})

(defn migrate-legacy!
  "Idempotently import `<home>/state/memory.edn` and `session-summaries.edn`
  into `<home>/state/theseus.bdb` in one atomic batch. Legacy EDN files are
  left untouched as read-only backup."
  ([] (migrate-legacy! {}))
  ([{:keys [db-path] :or {db-path (default-db-path)} :as opts}]
   (if-not (available? opts)
     {:ok? false :error :binary-missing :db-path db-path}
     (let [had-db? (db-exists? db-path)
           mem-path (fs/path (config/home) "state" "memory.edn")
           sum-path (fs/path (config/home) "state" "session-summaries.edn")
           memories (if (fs/regular-file? mem-path)
                      (let [v (aio/read-edn-safe mem-path [])] (if (sequential? v) (vec v) []))
                      [])
           summaries (if (fs/regular-file? sum-path)
                       (let [m (aio/read-edn-safe sum-path {})] (if (map? m) m {}))
                       {})
           mem-ops (vec (map-indexed
                         (fn [idx e]
                           (let [id (str (or (:memory/id e) (str "mem-" idx)))]
                             {:op "put" :id (str "mem/" id) :doc (memory->doc idx (assoc e :memory/id id))}))
                         memories))
           sum-ops (vec (for [[sid rec] summaries
                              :when (map? rec)]
                          {:op "put" :id (str "summary/" (str sid)) :doc (summary->doc sid rec)}))
           all-ops (into mem-ops sum-ops)
           ensured (ensure-db! db-path opts)]
       (if-not (:ok? ensured)
         {:ok? false :error (:err ensured) :db-path db-path}
         (do
           (when (and had-db? (seq all-ops))
             (snapshot-create! db-path (str "pre-migrate-" (System/currentTimeMillis)) opts))
           (let [res (if (seq all-ops)
                       (batch! db-path all-ops opts)
                       {:ok? true :data []})
                 ver (when (:ok? res) (verify db-path opts))]
             {:ok? (boolean (and (:ok? res) (:ok? ver)))
              :db-path db-path
              :memories-imported (count mem-ops)
              :summaries-imported (count sum-ops)
              :verify (:data ver)
              :err (or (when-not (:ok? res) (:err res))
                       (when (and ver (not (:ok? ver))) (:err ver)))})))))))

(defn -main [& args]
  (let [cmd (or (first args) "verify")]
    (case cmd
      "migrate" (let [r (migrate-legacy!)]
                  (prn r)
                  (System/exit (if (:ok? r) 0 1)))
      "verify" (let [r (verify)]
                 (prn r)
                 (System/exit (if (:ok? r) 0 1)))
      (do (println "Usage: bb blooddb:migrate | bb blooddb:verify")
          (System/exit 2)))))
