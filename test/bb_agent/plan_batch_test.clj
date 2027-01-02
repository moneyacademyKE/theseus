(ns bb-agent.plan-batch-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.plan :as plan]
            [bb-agent.platform :as platform]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [dir (fs/create-temp-dir {:prefix "theseus-plan-batch-"})]
    (try
      (with-redefs [config/home (constantly (str dir))]
        (f dir))
      (finally
        (platform/delete-tree-safe! dir)))))

(deftest advance-transitions-steps-respecting-dag-and-completes-plan
  (with-tmp-home
    (fn [dir]
      (let [sid "adv-sess-1"
            emitted (atom [])
            cfg {:session/id sid
                 :cwd (str dir)
                 :plan/auto-checkpoint? false
                 :status/emit #(swap! emitted conj %)}]
        ;; Step 2 depends on Step 3; Step 3 depends on Step 1 -> DAG order is 1 -> 3 -> 2.
        (plan/init-plan! sid "DAG Advance"
                         [{:title "Step 1: Scaffold"}
                          {:title "Step 2: Finalize" :depends-on [3]}
                          {:title "Step 3: Implement" :depends-on [1]}])
        (testing "advance without started step and without :step_id errors cleanly"
          (let [r (plan/run-plan-tool {:action "advance" :note "oops"} cfg)]
            (is (= :error (:status r)))
            (is (false? (:executed? r)))))
        (testing "advance with explicit :step_id completes step 1 with :note and starts ready step 3"
          (reset! emitted [])
          (let [r (plan/run-plan-tool {:action "advance" :step_id 1 :note "scaffold ready"} cfg)]
            (is (= :ok (:status r)))
            (is (true? (:executed? r)))
            (is (= 1 (:index (:completed-step r))))
            (is (= :done (:status (:completed-step r))))
            (is (= "scaffold ready" (:note (:completed-step r))))
            (is (= 3 (:index (:started-step r))))
            (is (= :in-progress (:status (:started-step r))))
            (is (false? (:all-done? r)))
            (is (= 1 (count @emitted)) "emits exactly ONE Plan Card update")))
        (testing "advance with no :step_id completes active in_progress step 3 and starts step 2"
          (reset! emitted [])
          (let [r (plan/run-plan-tool {:action "advance" :result "impl green"} cfg)]
            (is (= :ok (:status r)))
            (is (= 3 (:index (:completed-step r))))
            (is (= "impl green" (:note (:completed-step r))))
            (is (= 2 (:index (:started-step r))))
            (is (= :in-progress (:status (:started-step r))))
            (is (false? (:all-done? r)))
            (is (= 1 (count @emitted)))))
        (testing "advance on final step sets :all-done? true, :started-step nil, and archives plan"
          (reset! emitted [])
          (let [r (plan/run-plan-tool {:action "advance" :note "all shipped"} cfg)]
            (is (= :ok (:status r)))
            (is (= 2 (:index (:completed-step r))))
            (is (nil? (:started-step r)))
            (is (true? (:all-done? r)))
            (is (= :completed (:status (:plan r))))
            (is (= 1 (count @emitted)))
            (is (= 1 (count (plan/list-archived-plans 10))))))))))

(deftest batch-update-applies-multi-step-transitions-and-validates-strictly
  (with-tmp-home
    (fn [dir]
      (let [sid "batch-sess-1"
            emitted (atom [])
            cfg {:session/id sid
                 :cwd (str dir)
                 :status/emit #(swap! emitted conj %)}]
        (plan/init-plan! sid "Batch Plan"
                         [{:title "Step 1: Parse"}
                          {:title "Step 2: Optional migration"}
                          {:title "Step 3: Wire runtime" :depends-on [1 2]}
                          {:title "Step 4: Lint" :depends-on [3]}])
        (testing "rejects empty, non-sequential, or >12 :updates cleanly"
          (doseq [bad [nil [] "not-a-vec" (vec (repeat 13 {:step_id 1 :status "done"}))]]
            (let [r (plan/run-plan-tool {:action "batch_update" :updates bad} cfg)]
              (is (= :error (:status r)))
              (is (false? (:executed? r))))))
        (testing "rejects invalid status or DAG violation without mutating persisted plan"
          (let [r-bad-status (plan/run-plan-tool
                              {:action "batch_update"
                               :updates [{:step_id 1 :status "done"}
                                         {:step_id 2 :status "bogus"}]}
                              cfg)
                r-bad-dag (plan/run-plan-tool
                           {:action "batch_update"
                            :updates [{:step_id 3 :status "in_progress"}]}
                           cfg)]
            (is (= :error (:status r-bad-status)))
            (is (= :error (:status r-bad-dag)))
            (is (= [:pending :pending :pending :pending]
                   (mapv :status (:steps (plan/load-plan sid))))
                "failed batch must not partially mutate disk")))
        (testing "applies sequential transitions (done, skipped, in_progress) in one save + one card update"
          (reset! emitted [])
          (let [r (plan/run-plan-tool
                   {:action "batch_update"
                    :updates [{:step_id 1 :status "done" :note "parsed"}
                              {:step_id 2 :status "skipped" :note "not needed"}
                              {:step_id 3 :status "in_progress" :note "wiring"}]}
                   cfg)]
            (is (= :ok (:status r)))
            (is (true? (:executed? r)))
            (is (true? (:batch? r)))
            (is (= 3 (:applied r)))
            (is (= [:done :skipped :in-progress :pending]
                   (mapv :status (:steps (:plan r)))))
            (is (= "parsed" (:note (nth (:steps (:plan r)) 0))))
            (is (= "not needed" (:skip-reason (nth (:steps (:plan r)) 1))))
            (is (= 1 (count @emitted)) "emits exactly ONE Plan Card update")))
        (testing "supports failed status with fail-count increment"
          (let [r (plan/run-plan-tool
                   {:action "batch_update"
                    :updates [{:step_id 3 :status "failed" :note "compile err"}]}
                   cfg)]
            (is (= :ok (:status r)))
            (is (= :failed (:status (nth (:steps (:plan r)) 2))))
            (is (= 1 (:fail-count (nth (:steps (:plan r)) 2))))))))))

(deftest batch-update-coerces-a-numeric-string-step-id
  ;; The provider hands :step_id through JSON, so a step number arrives as the string "1"
  ;; just as readily as the integer 1. Refusing the string cost a whole round to change one
  ;; character, which makes a number-shaped string a step number rather than a fault.
  ;; Anything that is not a number still fails, and the failure names the form that works.
  (with-tmp-home
    (fn [dir]
      (let [sid "batch-sess-str"
            cfg {:session/id sid
                 :cwd (str dir)
                 :status/emit (constantly nil)}]
        (plan/init-plan! sid "String Steps"
                         [{:title "Step 1"} {:title "Step 2" :depends-on [1]}])
        (testing "a numeric string advances the step instead of costing a round"
          (let [r (plan/run-plan-tool
                   {:action "batch_update"
                    :updates [{:step_id "1" :status "done"}
                              {:step_id "2" :status "in_progress"}]}
                   cfg)]
            (is (= :ok (:status r))
                (str "a numeric string is a step number, got: " (:error/message r)))
            (is (= [:done :in-progress] (mapv :status (:steps (:plan r)))))))
        (testing "a step id that is not a number still fails, naming the working form"
          (let [r (plan/run-plan-tool
                   {:action "batch_update"
                    :updates [{:step_id "first" :status "done"}]}
                   cfg)]
            (is (= :error (:status r)))
            (is (str/includes? (str (:error/message r)) "integer :step_id"))
            (is (str/includes? (str (:error/message r)) "{:step_id 1 :status"))))))))
