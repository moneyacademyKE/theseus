(require '[bb-agent.graph-advice :as a] '[bb-agent.code-graph :as g]
         '[clojure.test :as t])

(t/deftest bd463b-distinct-warm-reads
  (let [paths (mapv #(str "src/bb_agent/" % ".clj")
                    ["code_graph" "graph_store" "graph_advice" "graph_changes" "graph_runtime" "graph_wiring"])
        reads (mapv #(hash-map :status :ok :path %) paths)
        snapshot (time (g/index "."))
        files #(set (map (fn [id] (get-in snapshot [:defs id :file])) (:vars %)))
        calls (atom 0) index g/index
        advise #(a/advise "read_file" % 1000)]
    (with-redefs [g/index (fn [root] (swap! calls inc) (index root))]
      (binding [a/*delivery* (a/delivery)]
        (let [jobs (mapv (fn [r] (future (advise r))) reads)
              hints (mapv #(-> @% :code-graph) jobs)]
          (t/is (= (mapv hash-set paths) (mapv files hints)))
          (t/is (= 1 @calls))))
      (binding [a/*delivery* (a/delivery)]
        (t/is (= (set paths) (files (:code-graph (advise {:status :ok :files reads})))))))
    (with-redefs [g/index (fn [_] (throw (ex-info "offline" {})))]
      (t/is (= reads (mapv advise reads))))))

(when-not (t/successful? (t/run-tests *ns*)) (System/exit 1))
