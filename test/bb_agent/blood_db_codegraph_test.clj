(ns bb-agent.blood-db-codegraph-test
  (:require [babashka.fs :as fs]
            [bb-agent.blood-db :as bdb]
            [bb-agent.blood-db-codegraph :as bdbcg]
            [bb-agent.test-support :as sup]
            [clojure.test :refer [deftest is testing]]))

(def ^:private sample-graph
  {:defs {"bb-agent.alpha/entry" {:file "src/bb_agent/alpha.clj" :row 10 :end 20}
          "bb-agent.beta/helper" {:file "src/bb_agent/beta.clj" :row 5 :end 15}
          "bb-agent.gamma/leaf"  {:file "src/bb_agent/gamma.clj" :row 1 :end 8}}
   :out {"bb-agent.alpha/entry" #{"bb-agent.beta/helper"}
         "bb-agent.beta/helper" #{"bb-agent.gamma/leaf"}}})

(deftest graph-to-batch-ops-pure-test
  (let [{:keys [nodes edges ops]} (bdbcg/graph->batch-ops sample-graph)]
    (is (= 3 nodes))
    (is (= 2 edges))
    (is (= 5 (count ops)))
    (is (= "put" (:op (first ops))))
    (is (= "edge" (:op (last ops))))
    (is (= "calls" (:relation (last ops))))))

(deftest live-codegraph-blooddb-sync-and-graph-rag-test
  (sup/live "blooddb binary" (bdb/available?)
    (let [dir (fs/create-temp-dir {:prefix "theseus-cg-bdb-"})
          db (str (fs/path dir "cg.bdb"))]
      (try
        (testing "branch-guarded atomic sync of nodes + directed call edges"
          (let [r (bdbcg/sync-graph! "." db {:graph sample-graph})]
            (is (:ok? r) (pr-str r))
            (is (true? (:merged? r)))
            (is (= 3 (:nodes r)))
            (is (= 2 (:edges r)))))
        (testing "single-call Graph-RAG context returns seeds, callers, callees, and files"
          (let [q (bdbcg/query-context! db "beta helper" {:hops 1})]
            (is (:ok? q) (pr-str q))
            (is (some #{"bb-agent.beta/helper"} (:vars q)))
            (is (some #{"bb-agent.alpha/entry"} (:callers q)))
            (is (some #{"bb-agent.gamma/leaf"} (:callees q)))
            (is (some #{"src/bb_agent/beta.clj"} (:affected q)))))
        (testing "direct incoming/outgoing edge lookups"
          (let [in-r (bdbcg/edges-for db "bb-agent.beta/helper" {:incoming? true})
                out-r (bdbcg/edges-for db "bb-agent.beta/helper" {:incoming? false})]
            (is (:ok? in-r) (pr-str in-r))
            (is (= ["bb-agent.alpha/entry"] (:peers in-r)))
            (is (:ok? out-r) (pr-str out-r))
            (is (= ["bb-agent.gamma/leaf"] (:peers out-r)))))
        (finally
          (fs/delete-tree dir))))))
