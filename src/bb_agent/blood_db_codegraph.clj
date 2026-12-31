(ns bb-agent.blood-db-codegraph
  "Persist and query Theseus's static CodeGraph inside BloodDB v0.9.0
  (`theseus.bdb`) using atomic document + directed-edge batches and
  in-process `libblooddb.dylib` FFI (`0.055 ms/call` repeated reads) with
  transparent CLI fallback.

  Keys use compact `cg/v/<ns>/<name>` IDs (staying well under BloodDB's
  256-byte encoded `@edge/FROM/REL/TO` physical key cap). Syncs run on an
  isolated branch and commit via guarded `merge --json-fields --no-dangling-edges`
  so a partial or failed sync never leaves dangling call edges on `main`."
  (:require [babashka.process :as proc]
            [bb-agent.blood-db :as bdb]
            [bb-agent.blood-db-ffi :as ffi]
            [bb-agent.blood-db-query :as bdbq]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.dream-branch :as dream-branch]
            [clojure.string :as str]))

(def node-prefix "cg/v/")
(def ^:private max-edge-key-bytes 240)

(defn var-key [sym-id]
  (str node-prefix sym-id))

(defn- key->var-id [k]
  (if (and (string? k) (str/starts-with? k node-prefix))
    (subs k (count node-prefix))
    (str k)))

(defn- encoded-edge-bytes [from rel to]
  (let [enc #(-> (str %) (str/replace "%" "%25") (str/replace "/" "%2F"))]
    (count (.getBytes (str "@edge/" (enc from) "/" (enc rel) "/" (enc to)) "UTF-8"))))

(defn graph->batch-ops
  "Pure transform: convert an assembled `code-graph` map (`{:defs :out}`) into
  BloodDB `batch --atomic` JSONL ops (node puts + directed `calls` edges).
  Skips edges whose encoded physical key would exceed BloodDB's 256-byte cap."
  [{:keys [defs out]}]
  (let [def-ids (set (keys defs))
        node-ops (mapv (fn [[id {:keys [file row end]}]]
                         (let [[ns-part name-part] (str/split (str id) #"/" 2)]
                           {:op "put"
                            :id (var-key id)
                            :doc (cond-> {:id (str id)
                                          :ns (or ns-part "")
                                          :name (or name-part (str id))
                                          :file (str (or file ""))}
                                   row (assoc :row (long row))
                                   end (assoc :end (long end)))}))
                       (sort-by key defs))
        edge-ops (vec (for [[caller callees] (sort-by key (or out {}))
                            :when (contains? def-ids caller)
                            callee (sort callees)
                            :when (and (contains? def-ids callee)
                                       (not= caller callee))
                            :let [fk (var-key caller)
                                  tk (var-key callee)]
                            :when (<= (encoded-edge-bytes fk "calls" tk) max-edge-key-bytes)]
                        {:op "edge" :from fk :relation "calls" :to tk :doc {:rel "calls"}}))]
    {:nodes (count node-ops)
     :edges (count edge-ops)
     :ops (into node-ops edge-ops)}))

(defn- git-head-sha [root]
  (try
    (let [{:keys [exit out]} (proc/shell {:out :string :err :string :continue true}
                                         "git" "-C" (str root) "rev-parse" "HEAD")]
      (when (zero? (long (or exit 1)))
        (let [s (str/trim (str out))]
          (when-not (str/blank? s) s))))
    (catch Exception _ nil)))

(defn sync-graph!
  "Persist an assembled `code-graph` map into `db-path` inside an isolated
  BloodDB branch with `batch --atomic` and guarded `--no-dangling-edges` merge.
  If `graph` is omitted, builds `(code-graph/index root)` first.
  Skips re-syncing when `cg/meta/head` already matches the repo's git HEAD SHA
  (unless `:force? true` or an explicit `:graph` map is passed)."
  ([root] (sync-graph! root (bdb/default-db-path) {}))
  ([root db-path] (sync-graph! root db-path {}))
  ([root db-path {:keys [graph chunk-size force?] :or {chunk-size 1500} :as opts}]
   (if-not (bdb/available? opts)
     {:ok? false :error :binary-missing :db-path db-path}
     (let [ensured (bdb/ensure-db! db-path opts)]
       (if-not (:ok? ensured)
         {:ok? false :error (:err ensured) :db-path db-path}
         (let [sha (git-head-sha root)
               prev (when (and sha (not force?))
                      (let [r (bdb/get-doc db-path "cg/meta/head" opts)]
                        (when (:ok? r) (:data r))))]
           (if (and sha prev (= sha (:git_sha prev)))
             {:ok? true :skipped? true :reason :up-to-date :git-sha sha
              :nodes (:nodes prev) :edges (:edges prev) :db-path db-path}
             (let [g (or graph (code-graph/index root))
                   {:keys [nodes edges ops]} (graph->batch-ops g)
                   ops (if sha
                         (conj ops {:op "put" :id "cg/meta/head"
                                    :doc {:git_sha sha :nodes nodes :edges edges}})
                         ops)
                   chunks (vec (partition-all (max 100 (long chunk-size)) ops))
                   branch-res (dream-branch/with-dream-branch!
                               db-path
                               (merge {:branch-name (str "cg-sync-" (System/currentTimeMillis))
                                       :no-dangling-edges? true
                                       :overlap-threshold nil}
                                      (select-keys opts [:dry-run? :branch-name :bin]))
                               (fn [db branch]
                                 (doseq [chunk chunks]
                                   (let [r (bdb/batch! db (vec chunk) (assoc opts :branch branch))]
                                     (when-not (:ok? r)
                                       (throw (ex-info (str "CodeGraph batch chunk failed: " (:err r)) r)))))))]
               (assoc branch-res :nodes nodes :edges edges :chunks (count chunks)
                      :git-sha sha :db-path db-path)))))))))

(defn query-context!
  "Single-call BloodDB Graph-RAG query over persisted CodeGraph nodes (`cg/v/`).
  Uses in-process `libblooddb.dylib` FFI when available (`:engine :ffi`),
  falling back cleanly to CLI (`:engine :cli`)."
  ([query] (query-context! (bdb/default-db-path) query {}))
  ([db-path query] (query-context! db-path query {}))
  ([db-path query {:keys [hops limit max-nodes max-edges direction explain?]
                   :or {hops 1 limit 6 max-nodes 12 max-edges 24 direction "both"}
                   :as opts}]
   (cond
     (not (bdb/db-exists? db-path))
     {:ok? false :error :not-found :db-path db-path}

     (str/blank? (str query))
     {:ok? true :engine :none :vars [] :callers [] :callees [] :affected [] :edges []}

     :else
     (let [argv (bdbq/context-args db-path {:text (str query)
                                            :prefix node-prefix
                                            :hops hops
                                            :direction direction
                                            :limit limit
                                            :max-nodes max-nodes
                                            :max-edges max-edges
                                            :explain? explain?})
           res (ffi/exec! argv opts)]
       (if-not (:ok? res)
         res
         (let [data (:data res)
               seeds (vec (keep #(some-> (:id %) key->var-id) (:seeds data)))
               seed-set (set seeds)
               nodes-by-id (into {} (map (fn [n] [(:id n) (:doc n)])) (:nodes data))
               edges (vec (:edges data))
               callers (->> edges
                            (filter #(contains? seed-set (key->var-id (:to %))))
                            (map #(key->var-id (:from %)))
                            distinct
                            (take 6)
                            vec)
               callees (->> edges
                            (filter #(contains? seed-set (key->var-id (:from %))))
                            (map #(key->var-id (:to %)))
                            distinct
                            (take 6)
                            vec)
               affected (->> (vals nodes-by-id)
                             (keep :file)
                             (remove str/blank?)
                             distinct
                             (take 6)
                             vec)]
           {:ok? true
            :engine (:engine res)
            :vars seeds
            :callers callers
            :callees callees
            :affected affected
            :edges (count edges)
            :coverage "BloodDB Graph-RAG cached static CodeGraph"}))))))

(defn edges-for
  "Fast incoming (callers) or outgoing (callees) edge lookup for a qualified
  symbol ID via in-process FFI (with CLI fallback)."
  ([sym-id] (edges-for (bdb/default-db-path) sym-id {}))
  ([db-path sym-id {:keys [incoming?] :as opts}]
   (if-not (bdb/db-exists? db-path)
     {:ok? false :error :not-found :edges []}
     (let [argv (cond-> ["edge" (str db-path) "list" (var-key sym-id) "--relation" "calls"]
                  incoming? (conj "--incoming"))
           res (ffi/exec! argv (assoc opts :ndjson? true))]
       (if-not (:ok? res)
         res
         (let [rows (if (sequential? (:data res)) (:data res) (when (:data res) [(:data res)]))]
           {:ok? true
            :engine (:engine res)
            :symbol (str sym-id)
            :direction (if incoming? :incoming :outgoing)
            :peers (mapv #(key->var-id (if incoming? (:from %) (:to %))) rows)}))))))
