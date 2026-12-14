(ns bb-agent.plan-engine-v2-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.plan :as plan]
            [bb-agent.provider :as provider]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-plan-v2-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest gap-a-resumable-plans-and-bounded-resume-prompt
  (with-tmp-home
    (fn [_]
      (plan/run-plan-tool {:action "init" :title "Overnight build" :steps ["Step A" "Step B"]}
                          {:session/id "res-1"})
      (plan/run-plan-tool {:action "complete" :step 1} {:session/id "res-1"})
      (let [rs (plan/resumable-plans)
            p1 (plan/record-resume! "res-1")
            prompt (plan/resume-prompt p1)]
        (is (= 1 (count rs)))
        (is (= "res-1" (:session/id (first rs))))
        (is (= 1 (:resume-count p1)))
        (is (str/includes? prompt "Overnight build"))
        (is (str/includes? prompt "Step B")))
      ;; Exhaust max-resumes (default 3) -> no longer resumable
      (plan/record-resume! "res-1")
      (plan/record-resume! "res-1")
      (is (empty? (plan/resumable-plans))))))

(deftest gap-b-core-auto-escalates-model-on-plan-stall
  (with-tmp-home
    (fn [tmp]
      (plan/init-plan! "esc-1" "Tricky fix" ["Verify"])
      (let [calls (atom 0)
            seen-models (atom [])
            seen-tiers (atom [])
            cfg {:provider :fake :model "infered/auto"
                 :approval/mode :auto-all
                 :plan/escalation-model "cx/gpt-6.2-sol"
                 :plan/completion-gate? false
                 :session/id "esc-1" :cwd tmp :hooks/enabled? false}]
        (with-redefs [provider/complete
                      (fn [_ req]
                        (let [n (swap! calls inc)]
                          (swap! seen-models conj (:model req))
                          (swap! seen-tiers conj (:infered/tier req))
                          (if (<= n 2)
                            {:content "" :tool/requests [{:id (str "tc-" n) :tool/name "plan"
                                                          :tool/args {:action "complete" :step 1 :verify_cmd "false"
                                                                      :note (str "attempt-" n)}}]}
                            {:content "Escalated and done." :tool/requests []})))]
          (let [t (core/run-turn! cfg "fix and verify")]
            (is (= 3 @calls))
            (is (true? (:plan/escalated? t)))
            (is (= "cx/gpt-6.2-sol" (last @seen-models)))
            (is (= "strong" (last @seen-tiers)))))))))

(deftest improvements-1-to-5-dag-timing-verify-all-skip-add-and-archive
  (with-tmp-home
    (fn [tmp]
      (let [cfg {:session/id "imp-1" :cwd tmp}]
        ;; #1 DAG dependencies + #3 verify_all_cmd
        (plan/run-plan-tool {:action "init"
                             :title "Full pipeline"
                             :steps [{:title "Build"}
                                     {:title "Test" :depends-on [1]}
                                     {:title "Optional lint"}]
                             :verify_all_cmd "true"}
                            cfg)
        ;; Starting step 2 before step 1 is done must fail
        (let [blocked (plan/run-plan-tool {:action "start" :step 2} cfg)]
          (is (= :error (:status blocked)))
          (is (str/includes? (:error/message blocked) "dependency")))
        ;; #4 add_step mid-flight
        (let [added (plan/run-plan-tool {:action "add_step" :title "Package"} cfg)]
          (is (= :ok (:status added)))
          (is (= 4 (count (get-in added [:plan :steps])))))
        ;; Complete step 1 with timing (#2)
        (plan/run-plan-tool {:action "start" :step 1} cfg)
        (Thread/sleep 20)
        (let [c1 (plan/run-plan-tool {:action "complete" :step 1} cfg)]
          (is (= :ok (:status c1)))
          (is (number? (get-in c1 [:plan :steps 0 :duration-ms]))))
        ;; Now step 2 succeeds; #4 skip step 3
        (plan/run-plan-tool {:action "start" :step 2} cfg)
        (plan/run-plan-tool {:action "complete" :step 2} cfg)
        (let [sk (plan/run-plan-tool {:action "skip" :step 3 :reason "covered by CI"} cfg)]
          (is (= :ok (:status sk)))
          (is (= :skipped (get-in sk [:plan :steps 2 :status]))))
        ;; Complete final step 4 -> runs verify_all_cmd, archives to state/plans/archive/ (#5), renders timing + skipped icon
        (let [fin (plan/run-plan-tool {:action "complete" :step 4} cfg)
              html (plan/render-plan-card-html (:plan fin))
              archived (plan/list-archived-plans)]
          (is (= :ok (:status fin)))
          (is (= :completed (get-in fin [:plan :status])))
          (is (str/includes? html "⏭️ Optional lint"))
          (is (str/includes? html "Plan completed and archived"))
          (is (= 1 (count archived))))))))
