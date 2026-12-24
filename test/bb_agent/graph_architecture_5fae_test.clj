(ns bb-agent.graph-architecture-5fae-test
  (:require [bb-agent.graph-changes :as changes]
            [bb-agent.graph-wiring :as wiring]
            [bb-agent.graph-advice]
            [clojure.test :refer [deftest is]]))

(def sources
  {"src/a.clj" "(ns a (:require [m :as m])) (defn x [] (m/y)) (def z m/y)"
   "src/b.clj" "(ns b (:require [m :as m])) (defn x [] (m/y))"
   "test/t.clj" "(ns t (:require [m :as m])) (defn x [] (m/y))"
   "modules/m/src/m.clj" "(ns m) (defn y [] 1) (defn q [] 1)"})

(deftest release-compares-pairs-not-counts
  (let [before (changes/snapshot sources)
        after (changes/snapshot (assoc sources
                                      "src/a.clj" "(ns a (:require [m :as m])) (defn x [] (m/q)) (def z m/y)"
                                      "modules/m/src/m.clj" "(ns m) (defn y [] 2) (defn q [] 1)"))
        report (with-redefs [changes/analyze (fn [_] (changes/change-capsule before after))]
                 (changes/release-advice {}))]
    (is (= [["a/x" "m/q"]] (:new-core-to-module-calls report)))
    (is (= [["a/x" "m/y"]] (:removed-core-to-module-calls report)))
    (is (= ["m/y"] (map :var (:contract-review report))))
    (is (= 2 (-> report :contract-review first :consumer-files)))
    (is (= 1 (get-in report [:counts :new-core-to-module-calls])))))

(deftest live-architecture-distinguishes-references
  (let [g {:defs (:defs (changes/snapshot sources))
           :edges [{:kind :calls :from "a/x" :to "m/y"}
                   {:kind :calls :from "b/x" :to "m/y"}
                   {:kind :calls :from "t/x" :to "m/y"}
                   {:kind :ref :from "a/z" :to "m/y"}]}
        r (with-redefs [wiring/inventory (constantly {})]
            (wiring/report "." g :architecture "all"))]
    (is (= :load-bearing-contract (-> r :contract-review first :classification)))
    (is (= [["a/x" "m/y"] ["b/x" "m/y"]] (:core-to-module-calls r)))
    (is (= 2 (count (wiring/regressions {} r))))
    (is (empty? (wiring/regressions r r)))))
