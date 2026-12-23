(ns bb-agent.graph-delivery-463b-test
  (:require [bb-agent.graph-advice :as a]
            [bb-agent.code-graph :as graph]
            [clojure.test :refer [deftest is]]))

(def x "src/bb_agent/tool.clj")
(def y "src/bb_agent/workflow.clj")
(def fixture {:defs {"a" {:file x :row 1} "z" {:file x :row 5 :end 10}
                     "b" {:file y :row 2}} :in {"z" ["b"]}})

(deftest ranked-working-set
  (is (= ["z" "b" "a"] (a/focus fixture [[x 1 20] [y 1 5]])))
  (is (= ["z"] (a/focus fixture [[x 7 8]])))
  (with-redefs [graph/index (constantly fixture)]
    (is (= ["b"] (get-in (a/advise "read_file" {:status :ok :path x} 1000) [:code-graph :callers])))
    (is (= ["z" "b" "a"] (get-in (a/advise "read_file" {:status :ok :files [{:path x} {:path y}]} 1000)
                                 [:code-graph :vars])))))

(deftest parallel-delivery-once-per-distinct-hint
  (with-redefs [graph/index (constantly fixture)]
    (binding [a/*delivery* (a/delivery)]
      (let [jobs (mapv (fn [p] (future (a/advise "read_file" {:status :ok :path p} 1000))) [x y x y x y])
            hints (keep :code-graph (mapv deref jobs))]
        (is (= 2 (count hints)))
        (is (= #{["z" "a"] ["b"]} (set (map :vars hints))))
        (is (pos? (:duplicate (a/metrics))))))))

(deftest bounded-fallback
  (let [r {:status :ok :path x}]
    (with-redefs [graph/index (constantly fixture)]
      (binding [a/*delivery* (atom {:seen #{} :remaining 1})]
        (is (= r (a/advise "read_file" r 1000)))))
    (with-redefs [graph/index (fn [_] (Thread/sleep 100) fixture)]
      (is (= r (a/advise "read_file" r 1))))))
