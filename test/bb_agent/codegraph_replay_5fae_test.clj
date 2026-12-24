(ns bb-agent.codegraph-replay-5fae-test
  (:require [bb-agent.code-graph] [bb-agent.graph-history] [clojure.test :as t]))
(load-file "script/codegraph_benchmark.bb")
(alias 'b 'codegraph-benchmark)
(t/deftest change-evidence
  (let [defs {"a/x" {:file "src/a.clj" :row 2 :end 5}}
        patch "+++ b/src/a.clj\n@@ -3 +2,0 @@"
        graph {:defs defs :tests {"test/a_test.clj" #{}}}]
    (t/is (empty? (b/touched defs patch)))
    (t/is (= #{"a/x"} (b/touched defs (str patch "\n@@ -2,0 +4 @@"))))
    (t/is (= ["test/a_test.clj"] (b/combined #'bb-agent.code-graph/rank-tests graph {} ["a/x"] [])))
    (t/is (= ["test/a_test.clj"] (b/combined #'bb-agent.code-graph/rank-tests graph graph ["a/x"] ["a/x"])))
    (t/is (= {"d" 4 "e" :no-candidate "f" :not-indexed}
             (b/diagnose {:tests {"e" #{}}} ["a" "b" "c" "d"] #{"a" "d" "e" "f"} 3)))))

(t/deftest bd463b-cutoff-accounting
  (let [score #(b/relevance #{:b :e} %1 %2)]
    (t/is (= [0 1 2] (mapv #(-> (score [:a :b :c :d :e] %) :hits) [1 3 5])))
    (t/is (= {:hits 0 :outside-oracle 1 :actual 2 :abstentions 0} (score [:a] 3)))
    (t/is (= {:hits 0 :outside-oracle 0 :actual 2 :abstentions 1} (score [] 3)))))


(t/deftest paired-parent-evidence
  (let [seen (atom [])
        rank (fn [g focus]
               (swap! seen conj [(:snapshot g) (:cochanges g) focus])
               [{:file "x" :score 1}])
        predictions (b/predict {:legacy rank :hybrid rank} :parent
                               {:snapshot :before :cochanges :future}
                               {:after {:snapshot :after :cochanges :future}
                                :old [:old] :new [:new]} nil)]
    (t/is (= (repeat 2 [[:before :parent [:old]] [:after :parent [:new]]])
             (partition 2 @seen)))
    (t/is (= [["x"] ["x"]] (mapv :files predictions)))
    (t/is (= 24 (count (set (concat (keys b/fixed) (keys b/holdout) b/independent)))))))

(t/deftest cutoff-outcomes
  (let [row (b/outcome {} #{"b" "c"} {:files ["a" "b"] :rank-us 4} 1)
        totals (b/summary [row row])]
    (t/is (= {"b" 2 "c" :not-indexed} (:misses row)))
    (t/is (= ["a"] (:predictions row)))
    (t/is (= [4 2 8 0.0] (mapv totals [:misses :suggestions :rank-us :precision])))))

(t/deftest history-only-association
  (let [defs {"a/x" {:file "src/a.clj"} "b/y" {:file "src/b.clj"}}
        g {:defs defs :tests {"test/other.clj" #{}}}
        pairs (bb-agent.graph-history/pairs "@\nsrc/a.clj\ntest/other.clj\n@\nsrc/b.clj")]
    (t/is (empty? (bb-agent.code-graph/rank-tests g ["a/x"])))
    (t/is (= [[:cochange 1]] (mapv :why (bb-agent.code-graph/rank-tests (assoc g :cochanges pairs) ["a/x"]))))
    (t/is (= [3 5] (mapv #(bb-agent.code-graph/test-budget defs %) [["a/x"] (keys defs)])))))
