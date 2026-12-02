(ns bb-agent.workflow-test
  (:require [bb-agent.tool :as tool]
            [bb-agent.workflow :as wf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.util.concurrent CountDownLatch TimeUnit)))

(deftest code-mode-tool-chaining-and-filtering
  (testing "script chains call-tool in a loop and returns only the compact aggregate"
    (let [calls (atom [])
          res (wf/run-workflow!
               {:script "(let [files (:files args)
                               counts (mapv (fn [f]
                                              (let [r (call-tool \"read_file\" {:path f})]
                                                [f (count (:output r))]))
                                            files)]
                           (phase \"aggregate\")
                           (log \"processed\" (count counts) \"files\")
                           {:total (reduce + (map second counts)) :files (mapv first counts)})"
                :args {:files ["a.clj" "b.clj"]}
                :description "Count chars across files"}
               {:workflow/call-tool (fn [tname targs]
                                      (swap! calls conj [tname targs])
                                      {:status :ok :output (if (= "a.clj" (:path targs)) "12345" "678")})})]
      (is (= :ok (:status res)))
      (is (= 2 (count @calls)))
      (is (= {:total 8 :files ["a.clj" "b.clj"]} (:result res)))
      (is (some #(str/includes? % "processed 2 files") (:logs res))))))

(deftest parallel-fanout-runs-concurrently-and-preserves-order
  (testing "parallel executes items concurrently and returns results in original order"
    (let [entered (CountDownLatch. 2)
          res (wf/run-workflow!
               {:script "(parallel [:first :second]
                           (fn [item]
                             (:output (call-tool \"probe\" {:item item}))))"}
               {:workflow/call-tool
                (fn [_ {:keys [item]}]
                  (.countDown entered)
                  (let [both? (.await entered 2 TimeUnit/SECONDS)]
                    (when (= item :first) (Thread/sleep 30))
                    {:status :ok :output [item both?]}))})]
      (is (= :ok (:status res)))
      (is (= [[:first true] [:second true]] (:result res))))))

(deftest pipeline-phase-log-and-agent-primitive
  (testing "pipeline, phase emit, and agent primitive with :format :json work together"
    (let [emitted (atom [])
          res (wf/run-workflow!
               {:script "(phase \"analyze\")
                         (let [items (pipeline [\"x\" \"y\"]
                                       (fn [k]
                                         (agent (str \"analyze \" k) {:role \"analyst\" :format :json})))]
                           (phase \"done\")
                           items)"
                :description "Staged agent pipeline"}
               {:status/emit #(swap! emitted conj %)
                :workflow/run-agent (fn [prompt opts]
                                      (str "{\"ok\":true,\"role\":\"" (:role opts) "\",\"p\":\"" prompt "\"}"))})]
      (is (= :ok (:status res)))
      (is (= 2 (count (:result res))))
      (is (every? true? (map :ok (:result res))))
      (is (= ["analyze" "done"] (keep #(when (= :workflow/phase (:status %)) (:phase %)) @emitted))))))

(deftest sandbox-security-caps-and-timeout
  (testing "blocks System/exit and raw slurp inside workflow sandbox"
    (let [r1 (wf/run-workflow! {:script "(System/exit 1)"} {})
          r2 (wf/run-workflow! {:script "(slurp \"/etc/passwd\")"} {})]
      (is (= :error (:status r1)))
      (is (= :error (:status r2)))))
  (testing "blocks nested run_workflow recursion"
    (let [r (wf/run-workflow! {:script "(call-tool \"run_workflow\" {:script \"1\"})"}
                              {:workflow/call-tool (fn [_ _] {:status :ok})})]
      (is (= :error (:status r)))
      (is (str/includes? (str (:error/message r)) "recursive"))))
  (testing "enforces max-tool-calls and max-agents caps"
    (let [r-tools (wf/run-workflow! {:script "(dotimes [i 5] (call-tool \"ping\" {:i i}))"}
                                    {:workflow/max-tool-calls 2
                                     :workflow/call-tool (fn [_ _] {:status :ok})})
          r-agents (wf/run-workflow! {:script "(dotimes [i 4] (agent (str \"q\" i)))"}
                                     {:workflow/max-agents 2
                                      :workflow/run-agent (fn [_ _] "ok")})]
      (is (= :error (:status r-tools)))
      (is (= :error (:status r-agents)))))
  (testing "enforces wall-clock timeout-ms"
    (let [r (wf/run-workflow! {:script "(loop [] (recur))" :timeout-ms 100} {})]
      (is (= :error (:status r)))
      (is (str/includes? (str/lower-case (str (:error/message r))) "timed out")))))

(deftest tool-router-dispatches-run-workflow
  (testing "tool/handle-tool-request runs run_workflow under :auto-safe"
    (let [res (tool/handle-tool-request
               {:tool/name "run_workflow"
                :approval/policy :auto-safe
                :tool/args {:script "(+ 20 22)" :description "smoke"}}
               {})]
      (is (= :ok (:status res)))
      (is (= 42 (:result res))))))
