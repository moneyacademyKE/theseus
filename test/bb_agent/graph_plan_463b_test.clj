(ns bb-agent.graph-plan-463b-test
  (:require [bb-agent.graph-advice :as a]
            [bb-agent.graph-changes :as changes]
            [bb-agent.code-graph :as graph]
            [bb-agent.plan :as plan]
            [clojure.test :refer [deftest is]]))

(deftest change-delivery
  (with-redefs [changes/analyze (fn [{:keys [mode]}] {:modified [mode]})]
    (doseq [[staged mode] [[true :staged] [false :unstaged]]]
      (is (= [mode] (get-in (a/advise "git_diff" {:status :ok :cwd "." :stdout "..." :staged staged} 100)
                            [:code-graph :modified]))))))

(deftest advisory-only
  (with-redefs [graph/index (constantly {:defs {"a/b" {:file "modules/x/src/a.clj"}}
                                         :in {"a/b" ["c/d"]}})
                plan/init-plan! (constantly {:steps []})
                plan/emit-plan! (constantly nil)]
    (let [r (plan/run-plan-tool {:action "init" :steps ["edit modules/x/src/a.clj"]} {})]
      (is (= {:steps []} (:plan r)))
      (is (= ["c/d"] (get-in r [:code-graph :affected-callers]))))))

(deftest cold-read
  (let [r {:status :ok :path "src/bb_agent/tool.clj"}]
    (with-redefs [graph/index (fn [_] (Thread/sleep 100) {})]
      (is (= :timeout (:code-graph/fallback (meta (a/advise "read_file" r 1))))))))

(deftest standalone-and-concurrent-reads
  (let [calls (atom 0)
        read! #(a/advise "read_file" {:status :ok :path "src/bb_agent/tool.clj"} 75)]
    (with-redefs [graph/index (fn [_] (swap! calls inc)
                                {:defs {"a/b" {:file "src/bb_agent/tool.clj" :row 1}}})]
      (is (= ["a/b"] (get-in (read!) [:code-graph :vars])))
      (binding [a/*delivery* (a/delivery)]
        (let [jobs (mapv (fn [_] (future (read!))) (range 8))]
          (is (= 1 (count (keep :code-graph (mapv deref jobs)))))
          (is (= 2 @calls)))))))
