(ns bb-agent.plan-engine-v2-test
  (:require [babashka.fs :as fs]
            [bb-agent.beads :as beads]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.plan :as plan]
            [bb-agent.plan-verify :as plan-verify]
            [bb-agent.provider :as provider]
            [bb-agent.telegram-delight :as delight]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-plan-v2-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest gap-a-resumable-plans-and-bounded-resume-prompt
  (with-tmp-home
    (fn [tmp]
      (let [cfg {:session/id "res-1" :outbox-root (str (fs/path tmp "outbox"))}]
        (plan/run-plan-tool {:action "init" :title "Overnight build" :steps ["Step A" "Step B"]} cfg)
        (plan/run-plan-tool {:action "complete" :step 1} cfg))
      (let [rs (plan/resumable-plans)
            p1 (plan/record-resume! "res-1")
            prompt (plan/resume-prompt p1)]
        (is (= 1 (count rs)))
        (is (= "res-1" (:session/id (first rs))))
        (is (= 1 (:resume-count p1)))
        (is (str/includes? prompt "Overnight build"))
        (is (str/includes? prompt "Step B")))
      ;; Exhaust max-resumes (default 3) -> no longer resumable
      (dotimes [_ 2] (plan/record-resume! "res-1"))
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
                 :session/id "esc-1" :cwd tmp :hooks/enabled? false
                 :outbox-root (str (fs/path tmp "outbox"))}]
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
      (let [cfg {:session/id "imp-1" :cwd tmp :outbox-root (str (fs/path tmp "outbox"))}]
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

(deftest failed-final-check-is-resumable-and-retry-preserves-step-evidence
  (with-tmp-home
    (fn [tmp]
      (let [sid "verify-replay"
            cfg {:session/id sid :cwd tmp :outbox-root (str (fs/path tmp "outbox"))}
            verify-all #(plan/run-plan-tool {:action "verify_all"} cfg)]
        (plan/run-plan-tool {:action "init" :steps ["Build" "Review"]
                             :verify_all_cmd "test -f marker"} cfg)
        (is (false? (:executed? (verify-all))) "cannot retry before steps are terminal")
        (plan/run-plan-tool {:action "complete" :step 1 :note "build witness"} cfg)
        (let [failed (plan/run-plan-tool {:action "skip" :step 2 :reason "covered elsewhere"} cfg)
              pending (plan/load-plan sid)
              card (plan/render-plan-card-html pending)]
          (is (str/includes? (:error/message failed) "failed (exit 1)"))
          (is (empty? (plan/list-archived-plans)))
          (is (not (str/includes? card "completed and archived")))
          (is (str/includes? card "awaiting whole-plan verification"))
          (is (= [sid] (mapv :session/id (plan/resumable-plans))))
          (is (str/includes? (plan/resume-prompt pending) "verify_all"))
          (is (str/includes? (or (plan/completion-gate-nudge sid) "") "verify_all"))
          (is (str/includes? (plan/plan-state-block sid) "verify_all"))
          (let [retry (verify-all)]
            (is (= :error (:status retry)))
            (is (= 1 (get-in retry [:verify-all :exit])))
            (is (= pending (plan/load-plan sid))))
          (spit (str (fs/path tmp "marker")) "ok")
          (let [result (verify-all)]
            (is (= :ok (:status result)))
            (is (= 0 (get-in result [:verify-all :exit])))
            (is (= (:steps pending) (:steps (plan/load-plan sid))))
            (is (= 1 (count (plan/list-archived-plans))))
            (is (empty? (plan/resumable-plans)))
            (is (nil? (plan/completion-gate-nudge sid)))
            (is (false? (:executed? (verify-all))) "finished plans cannot rerun the check")))))))

(deftest telegram-next-action-prefers-plan-verification-to-other-work
  (with-tmp-home
    (fn [tmp]
      (with-redefs [beads/repo-root (constantly tmp)
                    beads/ready-queue (constantly [{:id "bd-other" :title "Other work"}])]
        (let [sid "telegram-plan-work"
              cfg {:session/id sid :cwd tmp :outbox-root (str (fs/path tmp "outbox"))}
              next-action #(delight/highest-utility-next-action sid)]
          (plan/run-plan-tool {:action "init" :steps ["Build"]
                               :verify_all_cmd "test -f marker"} cfg)
          (is (= "⚡ Finish Step 1" (:label (next-action))))
          (is (= :error (:status (plan/run-plan-tool {:action "complete" :step 1} cfg))))
          (let [{:keys [label action prompt]} (next-action)]
            (is (= "⚡ Retry plan verification" label))
            (is (= "auto_next" action))
            (is (str/includes? prompt "verify_all")))
          (spit (str (fs/path tmp "marker")) "ok")
          (is (= :ok (:status (plan/run-plan-tool {:action "verify_all"} cfg))))
          (is (str/includes? (:prompt (next-action)) "bd-other")))))))

(deftest turn-nudges-verification-instead-of-accepting-premature-final
  (with-tmp-home
    (fn [tmp]
      (let [sid "gate-replay"
            cfg {:session/id sid :cwd tmp :outbox-root (str (fs/path tmp "outbox"))
                 :provider :fake :model "fake" :approval/mode :auto-all :hooks/enabled? false}
            requests (atom [])]
        (plan/run-plan-tool {:action "init" :steps ["Build"] :verify_all_cmd "test -f marker"} cfg)
        (plan/run-plan-tool {:action "complete" :step 1 :note "witness"} cfg)
        (with-redefs [provider/complete
                      (fn [_ req]
                        (case (count (swap! requests conj (:messages req)))
                          1 {:content "Done." :tool/requests []}
                          2 (do (spit (str (fs/path tmp "marker")) "ok")
                                {:content "" :tool/requests [{:id "retry" :tool/name "plan"
                                                              :tool/args {:action "verify_all"}}]})
                          {:content "Verification passed." :tool/requests []}))]
          (core/run-turn! cfg "What is the status?"))
        (is (= 3 (count @requests)))
        (is (str/includes? (or (-> @requests second last :content) "") "verify_all"))
        (is (= 1 (count (plan/list-archived-plans))))))))

(deftest verify-timeout-is-overridable-and-names-its-own-limit
  (with-tmp-home
    (fn [tmp]
      (let [sid "verify-timeout"
            cfg {:session/id sid :cwd tmp :outbox-root (str (fs/path tmp "outbox"))}]
        (plan/run-plan-tool {:action "init" :steps ["Build"]
                             :verify_all_cmd "sleep 2"} cfg)
        (testing "a slow verifier under a small rebound ceiling fails and names the limit"
          (let [r (with-redefs [plan-verify/*verify-timeout-ms* 100]
                    (plan/run-plan-tool {:action "complete" :step 1} cfg))
                msg (or (:error/message r) "")]
            (is (= :error (:status r)))
            (is (false? (:executed? r)))
            (is (str/includes? msg "timed out") msg)
            (is (str/includes? msg "100ms")
                (str "the timeout must name the ceiling it hit, got: " msg))
            (is (not (str/includes? msg "(30s)")) "no hardcoded 30s literal")
            (is (empty? (plan/list-archived-plans)) "a timed-out plan never archives")
            (is (= :active (:status (plan/load-plan sid))))
            (is (= [sid] (mapv :session/id (plan/resumable-plans))))))
        (testing "the same plan archives once the ceiling is raised"
          (let [r (with-redefs [plan-verify/*verify-timeout-ms* 30000]
                    (plan/run-plan-tool {:action "complete" :step 1} cfg))]
            (is (= :ok (:status r)))
            (is (= :completed (:status (plan/load-plan sid))))
            (is (= 1 (count (plan/list-archived-plans))))))))))

(deftest plan-field-verify-timeout-ms-beats-the-dynamic-binding
  (with-tmp-home
    (fn [tmp]
      (let [cfg {:cwd tmp :outbox-root (str (fs/path tmp "outbox"))}]
        (let [loose (assoc cfg :session/id "vt-field-loose")
              init (plan/run-plan-tool {:action "init" :steps ["Build"]
                                        :verify_all_cmd "sleep 2"
                                        :verify_timeout_ms 30000} loose)]
          (is (= :ok (:status init)))
          (is (= 30000 (get-in init [:plan :verify-timeout-ms]))
              "the plan records the ceiling it was created with")
          (testing "a loose plan field beats a tight dynamic binding"
            (let [r (with-redefs [plan-verify/*verify-timeout-ms* 50]
                      (plan/run-plan-tool {:action "complete" :step 1} loose))]
              (is (= :ok (:status r)))
              (is (= :completed (:status (plan/load-plan "vt-field-loose")))))))
        (testing "a tight plan field wins over a loose dynamic binding and names that limit"
          (let [tight (assoc cfg :session/id "vt-field-tight")
                archived-before (count (plan/list-archived-plans))]
            (plan/run-plan-tool {:action "init" :steps ["Build"]
                                 :verify_all_cmd "sleep 2"
                                 :verify_timeout_ms 50} tight)
            (let [r (with-redefs [plan-verify/*verify-timeout-ms* 30000]
                      (plan/run-plan-tool {:action "complete" :step 1} tight))
                  msg (or (:error/message r) "")]
              (is (= :error (:status r)))
              (is (str/includes? msg "50ms")
                  (str "the plan's own ceiling must win, got: " msg))
              (is (= archived-before (count (plan/list-archived-plans)))))))))))
