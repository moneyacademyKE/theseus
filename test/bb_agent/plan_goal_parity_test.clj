(ns bb-agent.plan-goal-parity-test
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.plan :as plan]
            [bb-agent.provider :as provider]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-flow :as flow]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- with-tmp-home [f]
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-plan-parity-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        (f tmp))
      (finally
        (fs/delete-tree tmp)))))

(deftest plan-card-renders-live-and-auto-archives-on-last-step
  (with-tmp-home
    (fn [_]
      (let [sent (atom [])
            edited (atom [])
            fl (flow/make-flow {:async? false})
            emit (flow/flow-emit fl {:bot-token "t"} 123 7)
            cfg {:session/id "p-card-1" :status/emit emit}]
        (with-redefs [delivery/send-message! (fn [_ _ text _]
                                               (swap! sent conj text)
                                               {:message-id 901})
                      delivery/edit-message-text! (fn [_ _ mid text _]
                                                    (swap! edited conj [mid text])
                                                    {:ok true})]
          (plan/run-plan-tool {:action "init"
                               :title "Export Sheets to xlsx + pdf"
                               :steps ["Extract URLs" "Export & verify"]} cfg)
          (plan/run-plan-tool {:action "start" :step 1} cfg)
          (plan/run-plan-tool {:action "complete" :step 1} cfg)
          (let [fin (plan/run-plan-tool {:action "complete" :step 2} cfg)]
            (is (= :completed (get-in fin [:plan :status])))
            (is (false? (plan/has-active-plan? "p-card-1")))
            (is (= 1 (count @sent)) "creates ONE dedicated Telegram plan card")
            (is (= 3 (count @edited)) "edits the same card in place for start + 2 completes")
            (is (every? #(= 901 (first %)) @edited))
            (let [final-html (second (last @edited))]
              (is (str/includes? final-html "✅ Export Sheets to xlsx + pdf"))
              (is (str/includes? final-html "☑️ Extract URLs"))
              (is (str/includes? final-html "☑️ Export &amp; verify"))
              (is (str/includes? final-html "Plan completed and archived.")))))))))

(deftest completion-gate-nudges-when-active-plan-has-unfinished-steps
  (with-tmp-home
    (fn [tmp]
      (plan/init-plan! "p-gate-1" "Ship feature" ["Write tests" "Verify green"])
      (let [calls (atom 0)
            seen-user-msgs (atom [])
            cfg {:provider :fake :model "infered/auto"
                 :session/id "p-gate-1" :cwd tmp :hooks/enabled? false}]
        (with-redefs [provider/complete
                      (fn [_ req]
                        (swap! calls inc)
                        (swap! seen-user-msgs conj (:content (last (:messages req))))
                        (if (= 1 @calls)
                          {:content "All done!" :tool/requests []}
                          {:content "Finished after completing remaining steps." :tool/requests []}))]
          (let [t (core/run-turn! cfg "finish the work")]
            (is (= 2 @calls) "completion gate intercepted premature finish and requested 1 more round")
            (is (str/includes? (second @seen-user-msgs) "unfinished step"))
            (is (= "Finished after completing remaining steps." (:assistant/final t)))))))))

(deftest plan-step-stall-escalation-and-auto-rollback-on-verify-failure
  (with-tmp-home
    (fn [tmp]
      (let [repo (str (fs/path tmp "repo"))
            f (str (fs/path repo "app.txt"))
            events (atom [])
            cfg {:session/id "p-rb-1" :cwd repo :status/emit #(swap! events conj %)}]
        (fs/create-dirs repo)
        (p/sh {:dir repo} "git" "init" "-q")
        (p/sh {:dir repo} "git" "config" "user.email" "t@t.local")
        (p/sh {:dir repo} "git" "config" "user.name" "T")
        (spit f "good-state\n")
        (p/sh {:dir repo} "git" "add" "app.txt")
        (p/sh {:dir repo} "git" "commit" "-q" "-m" "init")
        (plan/run-plan-tool {:action "init" :title "Safe edit" :steps ["Edit app"]} cfg)
        (let [st (plan/run-plan-tool {:action "start" :step 1} cfg)]
          (is (some? (get-in st [:plan :steps 0 :checkpoint-id])) "start records shadow checkpoint"))
        ;; Corrupt app.txt then fail verify_cmd twice
        (spit f "broken-state\n")
        (let [r1 (plan/run-plan-tool {:action "complete" :step 1 :verify_cmd "false" :rollback_on_fail true} cfg)]
          (is (= :error (:status r1)))
          (is (true? (:rolled-back? r1)))
          (is (= "good-state\n" (slurp f)) "auto-rollback restored tracked file")
          (is (not (:escalate-recommended? r1))))
        (let [r2 (plan/run-plan-tool {:action "complete" :step 1 :verify_cmd "false"} cfg)]
          (is (= :error (:status r2)))
          (is (true? (:escalate-recommended? r2)))
          (is (some #(= :plan/escalate (:status %)) @events)))))))
