(ns bb-agent.workflow-kit
  "Extended CodeGraph, outline, fast-test, and search-and-read helpers for
   Turbo Code Mode `run_workflow` scripts (v2.55.0, ADR 0257)."
  (:require [babashka.fs :as fs]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.graph-changes :as graph-changes]
            [clojure.string :as str]
            [clojure.test :as clj-test]))

(defn file-outline
  "Return top-level Clojure definitions [{:line N :kind k :name s}] for `path`
   in O(n) without reading the entire body into context."
  [path]
  (if-not (fs/regular-file? (str path))
    {:status :error :error/message (str "File not found: " path)}
    (let [lines (str/split-lines (slurp (str path)))
          defs (->> lines
                    (keep-indexed
                     (fn [i line]
                       (when-let [[_ kind nm]
                                  (re-find #"^\((defn-?|defmacro|defmethod|defmulti|defprotocol|defrecord|deftype|deftest|def)\s+(?:\^[^\s]+\s+)?([^\s\(\)\[\]\{\}]+)"
                                           line)]
                         {:line (inc i) :kind kind :name nm})))
                    vec)]
      {:status :ok :path (str path) :lines (count lines) :defs defs})))

(defn- path->test-ns [p]
  (-> (str p)
      (str/replace #"^.*/test/" "")
      (str/replace #"^test/" "")
      (str/replace #"\.clj$" "")
      (str/replace "/" ".")
      (str/replace "_" "-")))

(defn build-kit-bindings
  "Build extended CodeGraph/outline/test/search-and-read SCI bindings."
  [{:keys [cfg call-tool-fn parallel-fn inner-calls check-delimiters-fn]}]
  (let [changed-files-fn (fn changed-files-fn
                           ([] (changed-files-fn (:cwd cfg)))
                           ([dir]
                            (vec (:files (graph-changes/analyze {:root (str (or dir (:cwd cfg) "."))
                                                                 :mode :combined})))))
        read-range-fn (fn [path start-line end-line]
                        (call-tool-fn "read_file" {:path (str path)
                                                   :start-line (long start-line)
                                                   :end-line (long end-line)}))
        test-file-fn (fn [path]
                       (let [ns-sym (symbol (path->test-ns path))
                             out (java.io.StringWriter.)
                             summary (binding [*out* out]
                                       (require ns-sym :reload)
                                       (clj-test/run-tests ns-sym))
                             ok? (and (zero? (:fail summary 0)) (zero? (:error summary 0)))]
                         (swap! inner-calls conj {:tool/name "repl_eval"
                                                  :tool/args {:action "test" :file (str path)}
                                                  :status (if ok? :ok :error)})
                         (assoc summary :status (if ok? :ok :error) :ns (str ns-sym) :output (str out))))
        graph-context-fn (fn graph-context-fn
                           ([sym] (graph-context-fn sym (:cwd cfg)))
                           ([sym dir]
                            (code-graph/query (str (or dir (:cwd cfg) "."))
                                              {:graph_op "context" :query (str sym)})))
        graph-callees-fn (fn graph-callees-fn
                           ([sym] (graph-callees-fn sym (:cwd cfg)))
                           ([sym dir]
                            (code-graph/query (str (or dir (:cwd cfg) "."))
                                              {:graph_op "callees" :query (str sym)})))
        search-and-read-fn (fn search-and-read-fn
                             ([pattern] (search-and-read-fn pattern (:cwd cfg) 4))
                             ([pattern dir] (search-and-read-fn pattern dir 4))
                             ([pattern dir limit]
                              (let [d (str (or dir (:cwd cfg) "."))
                                    sr (call-tool-fn "search" {:pattern (str pattern) :path d})
                                    text (str (or (:output sr) (:stdout sr) ""))
                                    paths (->> (str/split-lines text)
                                               (keep #(second (re-find #"^([^:\s]+\.[a-zA-Z0-9]+):\d+:" %)))
                                               distinct
                                               (take (max 1 (long limit)))
                                               vec)
                                    reads (if (seq paths)
                                            (into {}
                                                  (map vector paths
                                                       (parallel-fn paths #(call-tool-fn "read_file" {:path %}))))
                                            {})]
                                {:search sr :matched-files paths :files reads})))
        check-syntax-fn (fn [paths]
                          (mapv (fn [p]
                                  (if-not (fs/regular-file? (str p))
                                    {:path (str p) :ok? false :error "File not found"}
                                    (let [err (check-delimiters-fn (slurp (str p)))]
                                      {:path (str p) :ok? (nil? err) :error err})))
                                paths))]
    {'changed-files changed-files-fn
     'file-outline file-outline
     'read-range read-range-fn
     'test-file test-file-fn
     'graph-context graph-context-fn
     'graph-callees graph-callees-fn
     'search-and-read search-and-read-fn
     'check-syntax check-syntax-fn}))
