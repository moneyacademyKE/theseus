(ns bb-agent.blood-db-query
  "BloodDB v0.9.0 query, provenance, governance, and export helpers.

  Pure argv builders + live wrappers layered over `bb-agent.blood-db`
  (`bdb/run-cmd!`, `bdb/default-db-path`, `bdb/db-exists?`,
  `bdb/default-lock-timeout-ms`) and `bb-agent.blood-db-ffi` (`ffi/exec!`)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-db :as bdb]
            [bb-agent.blood-db-ffi :as ffi]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private timeout-exit 124)

(defn- kw-or-str [x]
  (if (keyword? x) (name x) (str x)))

(defn- global-flags [{:keys [lock-timeout-ms durability]
                      :or {lock-timeout-ms bdb/default-lock-timeout-ms}}]
  (cond-> []
    durability (into ["--durability" (kw-or-str durability)])
    (some? lock-timeout-ms) (into ["--lock-timeout-ms" (str lock-timeout-ms)])))

(defn- add-repeated [argv flag vals]
  (let [items (cond
                (nil? vals) []
                (sequential? vals) vals
                :else [vals])]
    (reduce (fn [acc v]
              (if (some? v)
                (conj acc flag (kw-or-str v))
                acc))
            argv
            items)))

(defn- add-view-flags [argv {:keys [branch snapshot at commit]}]
  (cond-> argv
    snapshot (into ["--snapshot" (str snapshot)])
    (and branch (not snapshot)) (into ["--branch" (str branch)])
    (and (some? at) (not snapshot) (not branch)) (into ["--at" (str at)])
    (and (some? commit) (not snapshot) (not branch) (nil? at)) (into ["--commit" (str commit)])))

(defn- format-disjoint [item]
  (if (sequential? item)
    (str/join "," (map kw-or-str item))
    (kw-or-str item)))

(defn- add-guard-flags [argv {:keys [no-dangling-edges? asserts unique-relations disjoint-relations eval-suite]}]
  (let [disjoint-vals (when (some? disjoint-relations)
                        (if (sequential? disjoint-relations)
                          (map format-disjoint disjoint-relations)
                          [(format-disjoint disjoint-relations)]))]
    (cond-> argv
      no-dangling-edges? (conj "--no-dangling-edges")
      (some? asserts) (add-repeated "--assert" asserts)
      (some? unique-relations) (add-repeated "--unique-relation" unique-relations)
      (some? disjoint-vals) (add-repeated "--disjoint-relations" disjoint-vals)
      eval-suite (into ["--eval-suite" (str eval-suite)]))))

;; --- pure argv builders -----------------------------------------------------

(defn context-args
  "Build argv for `blooddb context DB ...` (single-call Graph-RAG)."
  [db-path {:keys [text vector id prefix limit hops direction relation
                   max-nodes max-edges where explain?] :as opts}]
  (-> (into (global-flags opts) ["context" (str db-path)])
      (cond->
        (some? text) (into ["--text" (str text)])
        (some? vector) (into ["--vector" (if (string? vector) vector (json/generate-string vector))])
        (some? id) (into ["--id" (str id)])
        prefix (into ["--prefix" (str prefix)])
        (some? limit) (into ["--limit" (str limit)])
        (some? hops) (into ["--hops" (str hops)])
        direction (into ["--direction" (kw-or-str direction)])
        relation (into ["--relation" (kw-or-str relation)])
        (some? max-nodes) (into ["--max-nodes" (str max-nodes)])
        (some? max-edges) (into ["--max-edges" (str max-edges)])
        (some? where) (add-repeated "--where" where)
        explain? (conj "--explain"))
      (add-view-flags opts)))

(defn search-args
  "Build argv for `blooddb search DB ...` with v0.9.0 `--where` and `--explain`."
  [db-path query {:keys [vector prefix limit where explain?] :as opts}]
  (-> (into (global-flags opts) ["search" (str db-path) "--text" (str query)])
      (cond->
        (some? vector) (into ["--vector" (if (string? vector) vector (json/generate-string vector))])
        (some? limit) (into ["--limit" (str limit)])
        prefix (into ["--prefix" (str prefix)])
        (some? where) (add-repeated "--where" where)
        explain? (conj "--explain"))
      (add-view-flags opts)))

(defn blame-args
  "Build argv for `blooddb blame DB ID ...`."
  [db-path id {:keys [rev] :as opts}]
  (-> (into (global-flags opts) ["blame" (str db-path) (str id)])
      (cond->
        (some? rev) (into ["--rev" (str rev)]))
      (add-view-flags opts)))

(defn review-args
  "Build argv for `blooddb review DB SOURCE ...`."
  [db-path source {into-branch :into :keys [protect overlap-threshold] :as opts}]
  (-> (into (global-flags opts) ["review" (str db-path) (str source)])
      (cond->
        into-branch (into ["--into" (str into-branch)])
        (some? protect) (add-repeated "--protect" protect)
        (some? overlap-threshold) (into ["--overlap-threshold" (str overlap-threshold)]))
      (add-guard-flags opts)))

(defn guarded-merge-args
  "Build argv for `blooddb merge DB SOURCE ...` with v0.9.0 invariant guards."
  [db-path source {:keys [branch json-fields? dry-run?] :as opts}]
  (-> (into (global-flags opts) ["merge" (str db-path) (str source)])
      (cond->
        branch (into ["--branch" (str branch)])
        json-fields? (conj "--json-fields")
        dry-run? (conj "--dry-run"))
      (add-guard-flags opts)))

(defn export-parquet-args
  "Build argv for `blooddb export DB --format parquet ...`."
  [db-path {:keys [prefix] :as opts}]
  (-> (into (global-flags opts) ["export" (str db-path) "--format" "parquet"])
      (cond->
        prefix (into ["--prefix" (str prefix)]))
      (add-view-flags opts)))

;; --- live wrappers ----------------------------------------------------------

(defn- run-query! [argv opts]
  (if (:bin opts)
    (bdb/run-cmd! argv opts)
    (ffi/exec! argv opts)))

(defn context!
  "Single-call Graph-RAG query returning {:seeds [...] :nodes [...] :edges [...] :truncated bool}."
  ([opts] (context! (bdb/default-db-path) opts))
  ([db-path opts]
   (if-not (bdb/db-exists? db-path)
     {:ok? true :exit 0 :out "" :data {:seeds [] :nodes [] :edges [] :truncated false}
      :err "" :bin (bdb/resolve-bin opts)}
     (run-query! (context-args db-path opts) opts))))

(defn search
  "BM25/hybrid search with v0.9.0 `--where` filters and `--explain`."
  ([query] (search (bdb/default-db-path) query {}))
  ([db-path query] (search db-path query {}))
  ([db-path query opts]
   (if-not (bdb/db-exists? db-path)
     {:ok? true :exit 0 :out "" :data {:hits []} :err "" :bin (bdb/resolve-bin opts)}
     (run-query! (search-args db-path query opts) opts))))

(defn blame
  "Return provenance/blame metadata for `id`."
  ([id] (blame (bdb/default-db-path) id {}))
  ([db-path id] (blame db-path id {}))
  ([db-path id opts]
   (if-not (bdb/db-exists? db-path)
     {:ok? false :exit 1 :out "" :data nil :err "db does not exist"
      :error :not-found :bin (bdb/resolve-bin opts)}
     (run-query! (blame-args db-path id opts) opts))))

(defn review!
  "Pre-merge branch review with overlap detection and invariant guards."
  ([source] (review! (bdb/default-db-path) source {}))
  ([db-path source] (review! db-path source {}))
  ([db-path source opts]
   (if-not (bdb/db-exists? db-path)
     {:ok? false :exit 1 :out "" :data nil :err "db does not exist"
      :error :not-found :bin (bdb/resolve-bin opts)}
     (run-query! (review-args db-path source opts) opts))))

(defn guarded-merge!
  "Merge `source` branch with v0.9.0 invariant guards and optional `--dry-run`."
  ([source] (guarded-merge! (bdb/default-db-path) source {}))
  ([db-path source] (guarded-merge! db-path source {}))
  ([db-path source opts]
   (if-not (bdb/db-exists? db-path)
     {:ok? false :exit 1 :out "" :data nil :err "db does not exist"
      :error :not-found :bin (bdb/resolve-bin opts)}
     (bdb/run-cmd! (guarded-merge-args db-path source opts) opts))))

(defn export-parquet!
  "Export BloodDB records to a Parquet file at `out-path`."
  ([out-path] (export-parquet! (bdb/default-db-path) out-path {}))
  ([db-path out-path] (export-parquet! db-path out-path {}))
  ([db-path out-path {:keys [timeout] :or {timeout bdb/default-timeout-ms} :as opts}]
   (let [bin (bdb/resolve-bin opts)]
     (cond
       (not (and (fs/regular-file? bin) (fs/executable? bin)))
       {:ok? false :exit -1 :out-path (str out-path) :bytes 0
        :err (str "blooddb binary missing: " bin) :error :binary-missing :bin bin}

       (not (bdb/db-exists? db-path))
       {:ok? false :exit 1 :out-path (str out-path) :bytes 0
        :err "db does not exist" :error :not-found :bin bin}

       :else
       (let [argv (export-parquet-args db-path opts)
             proc (apply p/process {:out :bytes :err :string :continue true} bin argv)
             res (deref proc timeout ::timeout)]
         (if (= res ::timeout)
           (do (p/destroy-tree proc)
               {:ok? false :exit timeout-exit :out-path (str out-path) :bytes 0
                :err "blooddb timed out" :error :timeout :bin bin})
           (let [{:keys [exit out err]} res
                 ok? (zero? exit)]
             (if ok?
               (do
                 (when-let [parent (fs/parent out-path)]
                   (fs/create-dirs parent))
                 (fs/write-bytes out-path out)
                 {:ok? true :exit 0 :out-path (str out-path) :bytes (count out)
                  :err (or err "") :bin bin})
               {:ok? false :exit exit :out-path (str out-path) :bytes 0
                :err (or err "") :bin bin}))))))))
