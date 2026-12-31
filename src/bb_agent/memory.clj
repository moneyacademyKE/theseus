(ns bb-agent.memory
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.beliefs :as beliefs]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.blood-db-query :as blood-db-query]
            [bb-agent.config :as config]
            [bb-agent.security :as sec]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [pod.babashka.go-sqlite3 :as sqlite]))

(defn memory-file []
  (fs/path (config/home) "state" "memory.edn"))

(defn sqlite-memory-file []
  (fs/path (config/home) "state" "memory.sqlite"))

(defn backend []
  (let [configured (:memory/backend (config/load-config))]
    (cond
      (= configured :sqlite) :sqlite
      (= configured :edn) :edn
      (= configured :blooddb) (if (blood-db/available?) :blooddb :edn)
      (and (nil? configured) (blood-db/available?) (blood-db/db-exists?)) :blooddb
      :else :edn)))

(defn- blooddb-doc->memory [row]
  (let [doc (or (:doc row) row)
        kind-s (:kind doc)
        status-s (:status doc)
        conf-s (:conf doc)
        src-s (:src doc)
        ev (:evidence_count doc)]
    (cond-> {:memory/id (str (or (:id doc) (str/replace-first (str (:id row)) #"^mem/" "")))
             :memory/text (or (:text doc) "")
             :memory/kind (if (and (string? kind-s) (not (str/blank? kind-s))) (keyword kind-s) :raw)}
      (and (string? status-s) (not (str/blank? status-s))) (assoc :memory/status (keyword status-s))
      (some? ev) (assoc :memory/evidence-count (long ev))
      (and (string? src-s) (not (str/blank? src-s))) (assoc :memory/src (keyword src-s))
      (and (string? conf-s) (not (str/blank? conf-s))) (assoc :memory/conf (keyword conf-s))
      (some? (:order doc)) (assoc :memory/order (long (:order doc))))))

(defn- memory->blooddb-doc [idx entry]
  (cond-> {:id (str (:memory/id entry))
           :text (or (:memory/text entry) "")
           :kind (name (or (:memory/kind entry) :raw))
           :order idx}
    (:memory/status entry) (assoc :status (name (:memory/status entry)))
    (some? (:memory/evidence-count entry)) (assoc :evidence_count (long (:memory/evidence-count entry)))
    (:memory/src entry) (assoc :src (if (keyword? (:memory/src entry)) (name (:memory/src entry)) (str (:memory/src entry))))
    (:memory/conf entry) (assoc :conf (if (keyword? (:memory/conf entry)) (name (:memory/conf entry)) (str (:memory/conf entry))))))

(defn- blooddb-load-memories []
  (let [res (blood-db/scan (blood-db/default-db-path) {:prefix "mem/"})]
    (if-not (:ok? res)
      (do (recovered/report! :bb-agent.memory/blooddb-load (ex-info (or (:err res) "blooddb scan failed") res))
          [])
      (->> (:data res)
           (map blooddb-doc->memory)
           (sort-by (fn [m] [(or (:memory/order m) Long/MAX_VALUE) (:memory/id m)]))
           (mapv #(dissoc % :memory/order))))))

(defn- blooddb-save-memories! [entries]
  (let [db (blood-db/default-db-path)
        v (vec entries)
        existing-res (blood-db/scan db {:prefix "mem/" :keys-only? true})
        existing-keys (if (:ok? existing-res)
                        (set (keep :id (:data existing-res)))
                        #{})
        new-keys (set (map #(str "mem/" (:memory/id %)) v))
        del-ops (for [k existing-keys :when (not (contains? new-keys k))]
                  {:op "delete" :id k})
        put-ops (map-indexed (fn [idx e]
                               {:op "put" :id (str "mem/" (:memory/id e))
                                :doc (memory->blooddb-doc idx e)})
                             v)
        ops (vec (concat del-ops put-ops))]
    (if (empty? ops)
      (do (blood-db/ensure-db! db) v)
      (let [res (blood-db/batch! db ops)]
        (when-not (:ok? res)
          (throw (ex-info (str "BloodDB save-memories! failed: " (:err res)) res)))
        v))))

(defn- with-sqlite [f]
  (let [path (sqlite-memory-file)]
    (fs/create-dirs (fs/parent path))
    (let [conn (sqlite/get-connection (str path))]
      (try
        (try (sqlite/execute! conn ["PRAGMA busy_timeout = 5000"])
             (catch Exception e (recovered/report! :bb-agent.memory/set-busy-timeout e)))
        (f conn)
        (finally
          (sqlite/close-connection conn))))))

(defn- ensure-sqlite! [conn]
  (sqlite/execute! conn ["CREATE TABLE IF NOT EXISTS memories (id TEXT PRIMARY KEY, text TEXT NOT NULL)"])
  (doseq [sql ["ALTER TABLE memories ADD COLUMN kind TEXT"
               "ALTER TABLE memories ADD COLUMN status TEXT"
               "ALTER TABLE memories ADD COLUMN evidence_count INTEGER"]]
    (try (sqlite/execute! conn [sql])
         (catch Exception e (recovered/report! :bb-agent.memory/extend-schema e))))
  nil)

(defn- safe-read-edn-str [s default]
  (if (and (string? s) (not (str/blank? s)))
    (try (edn/read-string s)
         (catch Exception _ default))
    default))

(defn- normalize-row [row]
  (let [m (into {} (map (fn [[k v]] [(keyword k) v]) row))
        status (safe-read-edn-str (:status m) nil)
        ev (:evidence_count m)]
    (cond-> {:memory/id (:id m)
             :memory/text (or (:text m) "")
             :memory/kind (or (safe-read-edn-str (:kind m) :raw) :raw)}
      status (assoc :memory/status status)
      (some? ev) (assoc :memory/evidence-count (long ev)))))

(defn- sqlite-load-memories []
  (with-sqlite
    (fn [conn]
      (ensure-sqlite! conn)
      (->> (sqlite/query conn ["SELECT id, text, kind, status, evidence_count FROM memories ORDER BY rowid"])
           (mapv normalize-row)))))

(defn- sqlite-save-memories! [entries]
  (with-sqlite
    (fn [conn]
      (ensure-sqlite! conn)
      (sqlite/execute! conn ["BEGIN IMMEDIATE"])
      (try
        (sqlite/execute! conn ["DELETE FROM memories"])
        (doseq [{:memory/keys [id text kind status evidence-count]} entries]
          (sqlite/execute! conn ["INSERT INTO memories (id, text, kind, status, evidence_count) VALUES (?, ?, ?, ?, ?)"
                                 (str id)
                                 (or text "")
                                 (when kind (pr-str kind))
                                 (when status (pr-str status))
                                 (when (some? evidence-count) (long evidence-count))]))
        (sqlite/execute! conn ["COMMIT"])
        (catch Exception e
          (try (sqlite/execute! conn ["ROLLBACK"])
               (catch Exception e (recovered/report! :bb-agent.memory/rollback e)))
          (throw e)))
      (vec entries))))

(def ^:private memory-file-cache (atom nil))

(defn load-memories []
  (case (backend)
    :sqlite (sqlite-load-memories)
    :blooddb (blooddb-load-memories)
    (let [p (memory-file)
          p-str (str p)]
      (if-not (fs/regular-file? p)
        []
        (let [mtime (.toMillis (fs/last-modified-time p))
              sz (fs/size p)
              cached @memory-file-cache]
          (if (and cached (= p-str (:path cached)) (= mtime (:mtime cached)) (= sz (:size cached)))
            (:entries cached)
            (let [entries (aio/read-edn-safe p [])]
              (reset! memory-file-cache {:path p-str :mtime mtime :size sz :entries entries})
              entries)))))))

(defn save-memories! [entries]
  (case (backend)
    :sqlite (sqlite-save-memories! entries)
    :blooddb (blooddb-save-memories! entries)
    (let [p (memory-file)
          v (vec entries)]
      (aio/write-private-file! p (pr-str v))
      (when (fs/regular-file? p)
        (reset! memory-file-cache {:path (str p)
                                   :mtime (.toMillis (fs/last-modified-time p))
                                   :size (fs/size p)
                                   :entries v}))
      v)))

(defn add-memory!
  "Upsert a belief entry with local negation-aware deduplication,
   non-destructive contradiction handling, and optional authorship-verified
   memory taint gating when opts carries :exposure. Kind defaults to :raw."
  ([text] (add-memory! text :raw))
  ([text kind-or-opts]
   (let [opts (if (map? kind-or-opts) kind-or-opts {:kind kind-or-opts})
         kind (or (:kind opts) :raw)
         verdict (when (:exposure opts)
                   (sec/memory-trust-verdict text (:exposure opts) (:user-messages opts)))]
     (if (and verdict (not (:allowed? verdict)))
       {:blocked? true :reason (:reason verdict) :verdict verdict}
       (let [entry (cond-> {:memory/id (str (random-uuid))
                            :memory/text text
                            :memory/kind kind}
                     (some? (:src opts)) (assoc :memory/src (:src opts))
                     (some? (:conf opts)) (assoc :memory/conf (:conf opts)))
             [entries saved] (beliefs/upsert-belief (load-memories) entry)]
         (save-memories! entries)
         saved)))))

(defn curate-memory!
  "Promote the entry with `id` to :curated. Throws when no entry
  carries that id — curating a ghost would silently do nothing."
  [id]
  (let [entries (load-memories)
        matches (filter #(= id (:memory/id %)) entries)]
    (if (empty? matches)
      (throw (ex-info "No memory with that id" {:memory/id id}))
      (let [updated (mapv (fn [entry]
                            (if (= id (:memory/id entry))
                              (assoc entry :memory/kind :curated)
                              entry))
                          entries)]
        (save-memories! updated)
        (assoc (first matches) :memory/kind :curated)))))

(defn- tokenize [text]
  (->> (or text "")
       str/lower-case
       (re-seq #"[a-z0-9]+")
       vec))

(defn- score-entry [query entry]
  (let [query-tokens (tokenize query)
        text-tokens (tokenize (:memory/text entry))
        text-set (set text-tokens)]
    (reduce (fn [score token]
              (if (contains? text-set token)
                (inc score)
                score))
            0
            query-tokens)))

(defn- kind-rank [entry]
  (if (= :curated (:memory/kind entry)) 0 1))

(defn- conf-rank [entry]
  (case (:memory/conf entry)
    :high 0
    :medium 1
    nil 1
    :low 2
    1))

(defn blame-memory
  "Return BloodDB provenance/blame for memory `id` when using the :blooddb backend."
  ([id] (blame-memory id {}))
  ([id opts]
   (if-not (= :blooddb (backend))
     {:ok? false :error :unsupported-backend :backend (backend)}
     (let [id-s (str id)
           full-id (if (str/starts-with? id-s "mem/") id-s (str "mem/" id-s))]
       (blood-db-query/blame (blood-db/default-db-path) full-id opts)))))

(defn- search-memories-scan [query limit]
  (->> (load-memories)
       (filter beliefs/active-entry?)
       (map (fn [entry]
              (assoc entry :memory/score (score-entry query entry))))
       (filter #(pos? (:memory/score % 0)))
       (sort-by (fn [entry] [(kind-rank entry) (conf-rank entry) (- (:memory/score entry)) (:memory/id entry)]))
       (take limit)
       vec))

(defn- blooddb-search-memories [query limit]
  (let [lim (max 15 (* 3 (long limit)))
        res (blood-db-query/context!
             (blood-db/default-db-path)
             {:text query
              :prefix "mem/"
              :hops 0
              :limit lim
              :max-nodes lim
              :where ["status!=retracted" "status!=superseded"]})]
    (when (:ok? res)
      (let [data (:data res)
            nodes-by-id (into {} (map (juxt :id identity)) (:nodes data))
            hits (->> (:seeds data)
                      (keep (fn [{:keys [id score]}]
                              (when-let [node (get nodes-by-id id)]
                                (when (:found node true)
                                  (let [entry (-> (blooddb-doc->memory node)
                                                  (dissoc :memory/order))
                                        s (double (or score 0.0))]
                                    (when (and (beliefs/active-entry? entry) (pos? s))
                                      (assoc entry :memory/score s)))))))
                      (sort-by (fn [entry] [(kind-rank entry) (conf-rank entry) (- (:memory/score entry)) (:memory/id entry)]))
                      (take limit)
                      vec)]
        (when (seq hits) hits)))))

(defn search-memories
  ([query] (search-memories query 5))
  ([query limit]
   (or (when (and (= :blooddb (backend)) (not (str/blank? (str query))))
         (blooddb-search-memories query limit))
       (search-memories-scan query limit))))

(defn attach-memories [prompt]
  (search-memories prompt 3))
