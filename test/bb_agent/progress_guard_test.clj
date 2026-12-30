(ns bb-agent.progress-guard-test
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.doctor :as doctor]
            [bb-agent.eval-harness :as eval-harness]
            [bb-agent.graph-changes :as graph-changes]
            [bb-agent.loop-break :as loop-break]
            [bb-agent.plan :as plan]
            [bb-agent.progress-guard :as pg]
            [bb-agent.provider :as provider]
            [bb-agent.self-heal :as self-heal]
            [bb-agent.session :as session]
            [bb-agent.stats :as stats]
            [bb-agent.subagent :as subagent]
            [bb-agent.taste :as taste]
            [bb-agent.telegram-lifecycle :as tg]
            [bb-agent.tool :as tool]
            [bb-agent.tool.shell-diag :as shell-diag]
            [bb-agent.truncation :as trunc]
            [bb-agent.usage :as usage]
            [bb-agent.workflow :as workflow]
            [bb-agent.workflow-helpers :as wf-helpers]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest same-file-edit-churn-nudges-escalates-halts-and-resets-on-test
  (testing "6 edits to same file nudges+escalates; 10 triggers synthesis"
    (let [req {:tool/name "clj_edit" :tool/args {:path "src/a.clj"}}
          res {:tool/name "clj_edit" :status :ok}
          after-5 (nth (iterate #(pg/observe-round (:tracker %) [req] [res]) {:tracker (pg/new-tracker)}) 5)
          r6 (pg/observe-round (:tracker after-5) [req] [res])
          after-9 (nth (iterate #(pg/observe-round (:tracker %) [req] [res]) r6) 3)
          r10 (pg/observe-round (:tracker after-9) [req] [res])]
      (is (= :ok (:verdict after-5)))
      (is (= :nudge (:verdict r6)))
      (is (true? (:escalate? r6)))
      (is (= :same-file-edit-churn (:reason r6)))
      (is (= :synthesize (:verdict r10)))
      (is (= :same-file-edit-churn (:reason r10)))))
  (testing "passing test resets edit churn counter"
    (let [edit-req {:tool/name "edit_file" :tool/args {:path "src/a.clj"}}
          edit-res {:tool/name "edit_file" :status :ok}
          after-5 (nth (iterate #(pg/observe-round (:tracker %) [edit-req] [edit-res]) {:tracker (pg/new-tracker)}) 5)
          after-test (pg/observe-round (:tracker after-5)
                                       [{:tool/name "repl_eval" :tool/args {:action "test" :file "a_test.clj"}}]
                                       [{:tool/name "repl_eval" :status :ok}])]
      (is (= {} (:file-edits (:tracker after-test)))))))

(deftest syntax-thrash-breaker-catches-distinct-errors
  (testing "five DIFFERENT failures still trip the aggregate error breaker"
    (let [req {:tool/name "repl_eval" :tool/args {:code "(bad"}}
          err (fn [m] {:tool/name "repl_eval" :status :error :error/message m})
          v1 (pg/observe-round (pg/new-tracker 0) [req] [(err "syntax error")] {:now-ms 1000})
          v2 (pg/observe-round (:tracker v1) [req] [(err "undefined symbol")] {:now-ms 2000})
          v3 (pg/observe-round (:tracker v2) [req] [(err "arity mismatch")] {:now-ms 3000})
          v4 (pg/observe-round (:tracker v3) [req] [(err "cannot resolve var")] {:now-ms 4000})
          v5 (pg/observe-round (:tracker v4) [req] [(err "wrong arg count")] {:now-ms 5000})
          v6 (pg/observe-round (:tracker v5) [req] [(err "bad form")] {:now-ms 6000})]
      (is (= :ok (:verdict v4)) "four distinct failures is not yet a pattern")
      (is (= :nudge (:verdict v5)))
      (is (= :error-thrash (:reason v5)))
      (is (true? (:escalate? v5)))
      (is (= :synthesize (:verdict v6)))
      (is (= :error-thrash (:reason v6))))))

(deftest stagnant-plan-watchdog-nudges-stops-and-resets-on-complete
  (let [req {:tool/name "read_file" :tool/args {:path "a.clj"}}
        res {:tool/name "read_file" :status :ok}
        after-24 (nth (iterate #(pg/observe-round (:tracker %) [req] [res] {:plan-active? true})
                               {:tracker (pg/new-tracker)}) 24)
        r25 (pg/observe-round (:tracker after-24) [req] [res] {:plan-active? true})
        after-39 (nth (iterate #(pg/observe-round (:tracker %) [req] [res] {:plan-active? true}) r25) 14)
        r40 (pg/observe-round (:tracker after-39) [req] [res] {:plan-active? true})
        reset-r (pg/observe-round (:tracker r25)
                                  [{:tool/name "plan" :tool/args {:action "complete" :step 1}}]
                                  [{:tool/name "plan" :status :ok}]
                                  {:plan-active? true})]
    (is (= :ok (:verdict after-24)))
    (is (= :nudge (:verdict r25)))
    (is (= :stagnant-plan (:reason r25)))
    (is (= :synthesize (:verdict r40)))
    (is (= 0 (:rounds-since-plan-progress (:tracker reset-r))))))

(deftest boot-plan-auto-resume-skips-stale-plans
  (let [home (str (fs/create-temp-dir {:prefix "theseus-boot-age-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (plan/init-plan! "telegram--1001" "Fresh plan" ["One"])
        (plan/init-plan! "telegram--1002" "Old plan" ["One"])
        (let [old-p (plan/load-plan "telegram--1002")
              stale-ts (- (System/currentTimeMillis) (* 60 60 1000))
              pfile (str (fs/path home "state" "plans" "telegram--1002.edn"))]
          (spit pfile (pr-str (assoc old-p :created-at stale-ts))))
        (let [resumed (tg/collect-resumable-plan-turns #{})]
          (is (= ["telegram--1001"] (mapv :session/id resumed))
              "only plans active within 10 minutes auto-resume at boot")))
      (finally
        (fs/delete-tree home)))))

(deftest doctor-accepts-max-turn-ms-config-key
  (let [check-fn @#'doctor/check-unknown-config-keys
        res (check-fn {:max-turn-ms 900000 :max-stagnant-ms 480000 :stagnant-clock-nudge-ms 300000
                       :pacing-nudge-ms 600000
                       :tools/mode :codemode :max-tool-rounds 200 :graceful-max-rounds? true})]
    (is (= :ok (:status res)) (:message res))))

(deftest sliding-progress-clock-resets-on-milestones-and-halts-on-stagnation
  (let [t0 1000000
        read-req {:tool/name "read_file" :tool/args {:path "a.clj"}}
        read-ok {:tool/name "read_file" :status :ok}
        test-req {:tool/name "repl_eval" :tool/args {:action "test"}}
        test-ok {:tool/name "repl_eval" :status :ok}
        tr0 (pg/new-tracker t0)
        ;; 6 min of reads: still under 8 min stagnant cap
        r1 (pg/observe-round tr0 [read-req] [read-ok] {:now-ms (+ t0 (* 6 60 1000))})
        ;; 7 min: passing test resets last-progress-ms!
        r2 (pg/observe-round (:tracker r1) [test-req] [test-ok] {:now-ms (+ t0 (* 7 60 1000))})
        ;; 12 min total (only 5 min since test): NOT halted, fires one-shot 10-min pacing nudge!
        r3 (pg/observe-round (:tracker r2) [read-req] [read-ok] {:now-ms (+ t0 (* 12 60 1000))})
        ;; 13 min total (6 min since test): pacing nudge does NOT repeat
        r4 (pg/observe-round (:tracker r3) [read-req] [read-ok] {:now-ms (+ t0 (* 13 60 1000))})
        ;; 15 min total (8 min since test with zero progress): halts with :stagnant-clock
        r5 (pg/observe-round (:tracker r4) [read-req] [read-ok] {:now-ms (+ t0 (* 15 60 1000))})]
    ;; 6 min of reads: the 5 min stall WARNING fires here now. Before v2.128.x
    ;; this rung did not exist, so a stalled turn got nothing until the 8 min
    ;; kill (81 of 123 halts, 0.0% verified). The kill below is unchanged.
    (is (= :nudge (:verdict r1)))
    (is (= :stagnant-clock (:reason r1)))
    (is (= :ok (:verdict r2)))
    (is (= (+ t0 (* 7 60 1000)) (:last-progress-ms (:tracker r2))))
    ;; clock restarted at 7 min, but the stall warning is one-shot per TURN
    ;; (reuses :nudged-reasons, same convention as :repeated-error-signature),
    ;; so the pacing nudge is what fires next
    (is (= :nudge (:verdict r3)))
    (is (= :pacing-nudge (:reason r3)))
    (is (false? (:escalate? r3)))
    (is (= :ok (:verdict r4)) "pacing nudge must fire at most once per turn")
    (is (= :synthesize (:verdict r5)))
    (is (= :stagnant-clock (:reason r5)))))

(deftest stagnant-clock-nudge-rung-warns-before-the-halt
  ;; The 8 min clock was the only thing that spoke on a stalled turn, and it
  ;; spoke by killing it: 81 of 123 halts (66%), 0.0% verified, 2283 tool calls
  ;; burned on turns that never landed. This rung warns at 5 min with the real
  ;; countdown attached; the halt itself stays exactly where it was.
  (let [t0 1000000
        read-req {:tool/name "read_file" :tool/args {:path "a.clj"}}
        read-ok {:tool/name "read_file" :status :ok}
        test-req {:tool/name "repl_eval" :tool/args {:action "test"}}
        test-ok {:tool/name "repl_eval" :status :ok}
        round (fn [t off-min]
                (pg/observe-round t [read-req] [read-ok] {:now-ms (+ t0 (* off-min 60 1000))}))
        tr0 (pg/new-tracker t0)
        r4 (round tr0 4)
        r5 (round (:tracker r4) 5)
        r6 (round (:tracker r5) 6)
        r8 (round (:tracker r6) 8)
        ;; a verified milestone restarts the clock, so 6 min elapsed is silent
        m0 (pg/observe-round tr0 [test-req] [test-ok] {:now-ms (+ t0 (* 4 60 1000))})
        m1 (round (:tracker m0) 6)
        ;; the band is a knob, not a constant
        tight (pg/observe-round tr0 [read-req] [read-ok]
                                {:now-ms (+ t0 (* 2 60 1000))
                                 :opts {:stagnant-clock-nudge-ms (* 90 1000)}})]
    (is (= :ok (:verdict r4)) "nothing fires below the warning threshold")
    (is (= :nudge (:verdict r5)) "a 5 minute stall warns instead of staying silent")
    (is (= :stagnant-clock (:reason r5)))
    (is (false? (:escalate? r5)) "the warning must not escalate")
    (is (re-find #"5 minutes with zero verified progress" (:message r5)))
    (is (re-find #"synthesized in 3 minutes" (:message r5))
        "the warning carries the real time left before the halt")
    (is (:stagnant-clock (:nudged-reasons (:tracker r5))) "warning is recorded as spent")
    (is (= :ok (:verdict r6)) "the warning fires at most once per turn")
    (is (= :synthesize (:verdict r8)) "the 8 minute halt is unchanged")
    (is (= :stagnant-clock (:reason r8)))
    (is (true? (:escalate? r8)))
    (is (= :ok (:verdict m1)) "a passing test inside the window suppresses the warning")
    (is (= :nudge (:verdict tight)) "the threshold is configurable via opts")))

(deftest subagent-inherits-parent-turn-deadline-ms
  (let [captured (atom nil)
        parent-deadline (+ (System/currentTimeMillis) 5000)
        res (subagent/run-subagent!
             {:prompt "check status"
              :role "research"}
             {:cwd (System/getProperty "user.dir")
              :max-turn-ms 900000
              :turn/deadline-ms parent-deadline
              :subagent/runner (fn [child-cfg _prompt]
                                 (reset! captured child-cfg)
                                 {:assistant/final "done" :turn/ok true})})]
    (is (= :ok (:status res)))
    (is (= parent-deadline (:turn/deadline-ms @captured)))
    (is (<= (:max-turn-ms @captured) 5000)
        "child subagent must inherit remaining budget, not a fresh 15-min clock")))

(deftest tool-request-clamps-shell-timeout-to-remaining-deadline
  (let [deadline (+ (System/currentTimeMillis) 2500)
        res (tool/handle-tool-request
             {:tool/name "shell"
              :tool/args {:cmd "echo ok" :timeout-ms 60000}
              :approval/policy :auto-all}
             {:cwd (System/getProperty "user.dir")
              :turn/deadline-ms deadline})]
    (is (= :ok (:status res)))
    (is (number? (:timeout-ms res)))
    (is (<= (:timeout-ms res) 2500)
        "shell timeout-ms must be clamped to remaining turn deadline")))

(deftest core-propagates-deadline-and-short-circuits-mid-round-tools
  (let [home (str (fs/create-temp-dir {:prefix "theseus-deadline-prop-"}))
        seen-cfgs (atom [])
        executed (atom [])]
    (try
      (with-redefs [config/home (constantly home)
                    provider/complete (fn [_provider _req]
                                        {:content nil
                                         :tool/requests [{:tool/name "shell"
                                                          :approval/policy :auto-all
                                                          :tool/args {:cmd "echo one"}}
                                                         {:tool/name "shell"
                                                          :approval/policy :auto-all
                                                          :tool/args {:cmd "echo two"}}]})
                    tool/handle-tool-request (fn [req cfg]
                                               (swap! seen-cfgs conj cfg)
                                               (swap! executed conj (:tool/name req))
                                               (Thread/sleep 120)
                                               {:tool/name (:tool/name req)
                                                :status :ok
                                                :executed? true
                                                :stdout "ok"})]
        (let [turn (core/run-turn!
                    {:provider :anthropic
                     :model "test-model"
                     :session/id "deadline-prop-test"
                     :cwd home
                     :max-tool-rounds 5
                     :max-turn-ms 80
                     :graceful-max-rounds? false
                     :approval/mode :auto}
                    "run two tools")]
          (is (true? (:turn/timed-out? turn)))
          (is (= 1 (count @executed))
              "second sequential tool must be skipped once wall-clock deadline expires mid-round")
          (is (number? (:turn/deadline-ms (first @seen-cfgs))))
          (is (fn? (:turn/cancelled? (first @seen-cfgs))))
          (is (true? ((:turn/cancelled? (first @seen-cfgs))))
              "round-cfg :turn/cancelled? must report true after deadline expires")
          (is (= 2 (count (:tool/results turn)))
              "skipped tool still emits a tool_result so history stays schema-valid")
          (is (true? (:cancelled? (second (:tool/results turn)))))))
      (finally
        (fs/delete-tree home)))))

(deftest workflow-turbo-codemode-aliases-batch-helpers-and-progress-credit
  (let [res (workflow/run-workflow!
             {:script "(let [repo (inspect-repo \".\")
                             files (read-many [\"a.clj\" \"b.clj\"])
                             greps (grep-many [\"foo\" \"bar\"] \".\")
                             edits (edit-many [{:path \"a.clj\" :old \"x\" :new \"y\"}])
                             checks (sh-many [\"bb lint\"])]
                         {:joined (str/join \",\" (sort (keys files)))
                          :json (json/generate-string {:n (count checks)
                                                       :g (count greps)
                                                       :e (count edits)
                                                       :has-repo (boolean (:git-status repo))})})"
              :description "turbo smoke"}
             {:workflow/call-tool (fn [tname targs]
                                    {:tool/name tname
                                     :status :ok
                                     :args targs
                                     :output "ok"})})]
    (is (= :ok (:status res)) (:error/message res))
    (is (= "a.clj,b.clj" (get-in res [:result :joined])))
    (is (= {:n 1 :g 2 :e 1 :has-repo true}
           (json/parse-string (get-in res [:result :json]) true)))
    (is (= 9 (count (:workflow/inner-calls res))))
    (testing "progress_guard credits passing tests/lint inside run_workflow"
      (let [t0 1000000
            tr0 (pg/new-tracker t0)
            t1 (+ t0 (* 6 60 1000))
            obs (pg/observe-round tr0
                                  [{:tool/name "run_workflow" :tool/args {}}]
                                  [res]
                                  {:now-ms t1})]
        (is (= :ok (:verdict obs)))
        (is (= t1 (:last-progress-ms (:tracker obs)))
            "inner passing `bb lint` inside run_workflow must reset stagnant clock")))))

(deftest adaptive-reasoning-effort-routes-and-escalates-cleanly
  (is (= "low" (core/adaptive-reasoning-effort "medium" "status")))
  (is (= "low" (core/adaptive-reasoning-effort "medium" "check daemon")))
  (is (= "medium" (core/adaptive-reasoning-effort "medium" "enable photo downloads on Insta")))
  (is (= "high" (core/adaptive-reasoning-effort "medium" "diagnose deadlock and race condition in session lane")))
  (is (= "high" (core/adaptive-reasoning-effort "medium" (apply str (repeat 320 "a")))))
  (is (= "max" (core/adaptive-reasoning-effort "max" "status")) "explicit max is preserved")
  (is (= "high" (core/escalate-reasoning-effort "low")))
  (is (= "high" (core/escalate-reasoning-effort "medium")))
  (is (= "max" (core/escalate-reasoning-effort "high")))
  (is (= "max" (core/escalate-reasoning-effort "max"))))

(deftest workflow-codegraph-and-verify-changed-helpers
  (let [cmds (atom [])]
    (with-redefs [graph-changes/analyze
                  (fn [_] {:files ["src/bb_agent/stats.clj"]
                           :tests ["test/e2e/stats_test.clj"]
                           :coverage {:complete? true}})]
      (let [res (workflow/run-workflow!
                 {:script "(verify-changed! \".\")"
                  :description "codegraph verify"}
                 {:workflow/call-tool (fn [tname targs]
                                        (swap! cmds conj [tname (:cmd targs)])
                                        {:tool/name tname :status :ok :output "ok"})})]
        (is (= :ok (:status res)) (:error/message res))
        (is (true? (get-in res [:result :ok?])))
        (is (= ["src/bb_agent/stats.clj"] (get-in res [:result :changed])))
        (is (= ["test/e2e/stats_test.clj"] (get-in res [:result :affected-tests])))
        (is (some #(str/includes? (str (second %)) "clj-kondo --lint \"src/bb_agent/stats.clj\"") @cmds))
        (is (some #(str/includes? (str (second %)) "e2e.stats-test") @cmds))))))

(deftest stats-speed-and-doctor-social-video-health
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v249-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (is (= :ok (:status (doctor/check-social-video-health))))
        (fs/create-dirs (fs/path home "state" "sessions"))
        (spit (str (fs/path home "state" "sessions" "telegram-1.edn"))
              (pr-str [{:tool/results [{:tool/name "run_workflow" :status :ok}
                                       {:tool/name "read_file" :status :error}]}
                       {:tool/results [{:tool/name "run_workflow" :status :ok}]
                        :turn/timed-out? true}]))
        (let [s (stats/speed-summary 5)]
          (is (= 1 (:sessions s)))
          (is (= 2 (:turns s)))
          (is (= 2 (:workflow/turns s)))
          (is (= 1 (:halts/timed-out s))))
        (fs/create-dirs (fs/path home "state" "social-video"))
        (fs/create-dirs (fs/path home "state" "instagram-watch"))
        (spit (str (fs/path home "state" "social-video" "creators.edn")) (pr-str {"a" {} "b" {}}))
        (spit (str (fs/path home "state" "social-video" "jobs.edn")) (pr-str {1 {:status :sent}}))
        (spit (str (fs/path home "state" "instagram-watch" "state.edn")) (pr-str {:seen-ids ["1" "2" "3"]}))
        (let [h (doctor/check-social-video-health)]
          (is (= :ok (:status h)))
          (is (str/includes? (:message h) "creators=2"))
          (is (str/includes? (:message h) "IG seen=3"))))
      (finally
        (fs/delete-tree home)))))

(deftest workflow-per-key-truncation-and-transactional-rollback
  (testing "compact-map-output keeps every key visible when a single value is huge"
    (let [big (apply str (repeat 2000 "x"))
          out (workflow/compact-map-output {:a big :b "small" :c "also-small"} 800)]
      (is (= #{:a :b :c} (set (keys out))))
      (is (true? (get-in out [:a :truncated?])))
      (is (= "small" (:b out)))
      (is (= "also-small" (:c out)))))
  (testing "edit-and-verify! rolls back edited file on lint error"
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-tx-edit-"}))
          f (str (fs/path dir "demo.clj"))]
      (try
        (spit f "(ns demo)\n(def x 1)\n")
        (with-redefs [graph-changes/analyze
                      (fn [_] {:files [f] :tests [] :coverage {:complete? true}})]
          (let [res (workflow/run-workflow!
                     {:script (str "(edit-and-verify! [{:path " (pr-str f) " :old \"1\" :new \"(broken\"}] " (pr-str dir) ")")
                      :description "tx rollback test"}
                     {:workflow/call-tool
                      (fn [tname targs]
                        (case tname
                          "edit_file" (do (doseq [e (or (:files targs) [targs])]
                                            (spit (:path e) "(ns demo)\n(def x (broken)\n"))
                                          {:tool/name "edit_file" :status :ok})
                          "shell" {:tool/name "shell" :status :error :error/message "lint failed"}
                          {:tool/name tname :status :ok}))})]
            (is (= :ok (:status res)) (:error/message res))
            (is (true? (get-in res [:result :rolled-back?])))
            (is (false? (get-in res [:result :ok?])))
            (is (= "(ns demo)\n(def x 1)\n" (slurp f))
                "original file bytes must be restored on lint failure")))
        (finally
          (fs/delete-tree dir))))))

(deftest wave2-read-with-callers-inproc-tests-arch-drift-and-plan-verify
  (testing "plan/suggest-verify-cmd formats CodeGraph test files into a bb -e command"
    (let [cmd (plan/suggest-verify-cmd ["test/bb_agent/stats_test.clj" "test/e2e/doctor_test.clj"])]
      (is (string? cmd))
      (is (str/includes? cmd "bb-agent.stats-test"))
      (is (str/includes? cmd "e2e.doctor-test"))))
  (testing "read-with-callers + verify-changed! exposes :architecture in workflow.clj"
    (with-redefs [graph-changes/analyze
                  (fn [_] {:files ["src/bb_agent/stats.clj"]
                           :tests []
                           :architecture {:contract-review [] :new-core-to-module-calls []}
                           :coverage {:complete? true}})]
      (let [res (workflow/run-workflow!
                 {:script "{:rwc (read-with-callers \"src/bb_agent/stats.clj\" \"bb-agent.stats/summary\" \".\")
                            :vc (verify-changed! \".\")}"
                  :description "wave2 smoke"}
                 {:workflow/call-tool (fn [tname _] {:tool/name tname :status :ok :output "ok"})})]
        (is (= :ok (:status res)) (:error/message res))
        (is (= "src/bb_agent/stats.clj" (get-in res [:result :rwc :path])))
        (is (map? (get-in res [:result :vc :architecture])))))))

(deftest wave3-taste-lint-eval-from-session-and-social-job-prune
  (testing "taste/lint-rules flags duplicate rules"
    (let [lint (taste/lint-rules [{:id "r1" :rule "Be concise" :hits 2}
                                  {:id "r2" :rule "  be   concise " :hits 1}])]
      (is (false? (:ok? lint)))
      (is (= 1 (count (:duplicates lint))))))
  (let [home (str (fs/create-temp-dir {:prefix "theseus-wave3-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (fs/create-dirs (fs/path home "state" "sessions"))
        (spit (str (fs/path home "state" "sessions" "telegram-99.edn"))
              (pr-str [{:model "m" :turn/ok false :turn/timed-out? true
                        :tool/results [{:tool/name "run_workflow" :status :ok}
                                       {:tool/name "shell" :status :error :error/message "exit 1"}]}]))
        (let [promoted (eval-harness/promote-session-turn! "telegram-99" 0)]
          (is (= 2 (:steps promoted)))
          (is (fs/regular-file? (:path promoted))))
        (fs/create-dirs (fs/path home "state" "social-video"))
        (spit (str (fs/path home "state" "social-video" "jobs.edn"))
              (pr-str {:a {:status :pending :since 100}
                       :b {:status :failed :since 10}
                       :c {:status :failed :since 20}
                       :d {:status :sent :since 30}}))
        (let [pruned (self-heal/prune-terminal-social-jobs! {:keep-recent 1})]
          (is (= 2 (:kept pruned)))
          (is (= 2 (:archived pruned)))
          (is (fs/regular-file? (fs/path home "state" "social-video" "jobs-archive.edn")))))
      (finally
        (fs/delete-tree home)))))

(deftest v251-session-coll-cap-delimiter-check-and-stale-plan-archive
  (testing "check-delimiters pinpoints unclosed/mismatched parens while ignoring strings & comments"
    (is (nil? (wf-helpers/check-delimiters "(let [x \"([{\"] ; )]}\n  (+ 1 2))")))
    (is (str/includes? (wf-helpers/check-delimiters "(let [x 1)") "expected ']'"))
    (is (str/includes? (wf-helpers/check-delimiters "(defn foo [x]") "Unclosed '('")))
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v251-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (let [big-map {:files (vec (repeat 200 {:content (apply str (repeat 200 "z"))}))}]
          (session/append-turn! "bloat-test" {:user/input "hi"
                                              :tool/results [{:tool/name "run_workflow" :status :ok :result big-map}]})
          (let [saved (first (session/load-turns "bloat-test"))]
            (is (true? (get-in saved [:tool/results 0 :result :truncated?]))
                "nested collection in :tool/results must be capped at persistence")))
        (plan/init-plan! "stale-plan-sess" "Old task" ["One"])
        (let [pfile (fs/path home "state" "plans" "stale-plan-sess.edn")
              old-ms (- (System/currentTimeMillis) (* 72 60 60 1000))]
          (fs/set-last-modified-time pfile old-ms)
          (let [res (self-heal/archive-stale-plans!)]
            (is (= 1 (:archived res)))
            (is (= :archived (:status (plan/load-plan "stale-plan-sess")))))))
      (finally
        (fs/delete-tree home)))))

(deftest v2129-delimiter-check-names-the-real-culprit
  (testing "character literals are data, not structure (was: 33 false 'Mismatched delimiter ]' rejects)"
    (is (nil? (wf-helpers/check-delimiters "(str \\) )"))
        "a closing-paren CHAR literal must not be read as a closer")
    (is (nil? (wf-helpers/check-delimiters "(println \\] )")))
    (is (nil? (wf-helpers/check-delimiters "(reduce + [1 2] :init 3)"))))
  (testing "an unterminated string is reported as the string, not as the paren it swallowed"
    (let [msg (wf-helpers/check-delimiters "(println \"hello)")]
      (is (str/includes? msg "Unclosed string"))
      (is (str/includes? msg "col 10"))
      (is (not (str/includes? msg "Unclosed '('"))
          "pointing at the list opener sends the model hunting the wrong character")))
  (testing "rejections quote the offending line so a repair needs no re-read"
    (is (str/includes? (wf-helpers/check-delimiters "(map char [\\{ \\})") "near: (map char"))
    (is (str/includes? (wf-helpers/check-delimiters "(+ 1 2)}") "near: (+ 1 2)}"))))

(deftest v252-rolling-session-compaction-archives-and-shrinks-hot-file
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v252-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (let [big (apply str (repeat 4000 "x"))
              turns (mapv (fn [i]
                            {:user/input (str "turn-" i)
                             :assistant/final (str "reply-" i)
                             :tool/requests [{:tool/name "shell" :tool/args {:cmd big}}]
                             :tool/results [{:tool/name "shell" :status :ok :stdout big}]})
                          (range 8))]
          (session/save-turns! "compact-sess" turns)
          (let [res (session/compact-session-file! "compact-sess" {:keep-full 2})
                after-turns (session/load-turns "compact-sess")
                arch-file (fs/path home "state" "sessions" "archive" "compact-sess.edn.jsonl")]
            (is (true? (:compacted? res)))
            (is (= 6 (:archived-turns res)))
            (is (< (:after-bytes res) (:before-bytes res)))
            (is (= 8 (count after-turns)))
            (is (nil? (:stdout (first (:tool/results (first after-turns)))))
                "older turns have raw tool payloads slimmed")
            (is (= big (:stdout (first (:tool/results (last after-turns)))))
                "newest keep-full turns stay verbatim")
            (is (fs/regular-file? arch-file)
                "raw older turns are archived losslessly"))))
      (finally
        (fs/delete-tree home)))))

(deftest v253-usage-compaction-keeps-all-turns-and-archives-excess-tool-events
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v253-"}))]
    (try
      (with-redefs [config/home (constantly home)]
        (let [turns (mapv (fn [i] {:usage/event :turn :session/id "s1" :tokens/total 100 :i i}) (range 3))
              tools (mapv (fn [i] {:usage/event :tool :session/id "s1" :tool/name "shell" :ok true :i i}) (range 10))]
          (fs/create-dirs (fs/path home "state"))
          (spit (str (usage/usage-file)) (pr-str (into turns tools)))
          (let [res (usage/compact-usage-file! {:keep-tool-events 4})
                hot (usage/load-events)]
            (is (true? (:compacted? res)))
            (is (= 6 (:archived res)))
            (is (= 7 (:kept res)))
            (is (= 3 (count (usage/turn-events hot))) "all :turn events must be preserved")
            (is (fs/regular-file? (fs/path (str (usage/usage-archive-file) ".jsonl")))
                "ADR 0267: excess tool events land in the append-only .jsonl archive"))))
      (finally
        (fs/delete-tree home)))))

(deftest v254-async-usage-buffer-stream-idle-scaling-and-codegraph-helpers
  (testing "adaptive-stream-idle-timeout-ms scales by reasoning effort and honors explicit override"
    (is (= 35000 (provider/adaptive-stream-idle-timeout-ms {:reasoning-effort "low"})))
    (is (= 60000 (provider/adaptive-stream-idle-timeout-ms {:reasoning-effort "medium"})))
    (is (= 120000 (provider/adaptive-stream-idle-timeout-ms {:reasoning-effort "high"})))
    (is (= 120000 (provider/adaptive-stream-idle-timeout-ms {:reasoning-effort "max"})))
    (is (= 9999 (provider/adaptive-stream-idle-timeout-ms {:reasoning-effort "low" :stream-idle-timeout-ms 9999}))))
  (testing "progress_guard credits passing run_workflow verify-changed! maps"
    (let [t0 1000000
          t1 (+ t0 (* 5 60 1000))
          tr0 (pg/new-tracker t0)
          obs (pg/observe-round tr0
                                [{:tool/name "run_workflow" :tool/args {}}]
                                [{:tool/name "run_workflow" :status :ok :result {:ok? true :lint {:status :ok}}}]
                                {:now-ms t1})]
      (is (= t1 (:last-progress-ms (:tracker obs))))))
  (testing "async usage/tool-event! buffers in memory immediately and flushes cleanly"
    (let [home (str (fs/create-temp-dir {:prefix "theseus-v254-"}))]
      (try
        (with-redefs [config/home (constantly home)]
          (usage/tool-event! {:tool "read_file" :session-id "s-async" :status :ok :ok true :ms 2})
          (is (= 1 (count (usage/load-events))))
          (usage/flush-pending!)
          (is (fs/regular-file? (usage/usage-file)))
          (is (= 1 (count (usage/load-events)))))
        (finally
          (fs/delete-tree home))))))

(deftest v255-edn-cache-workflow-kit-and-rollback-guard
  (testing "aio/read-edn-cached hits cache on repeated reads and increments cache-stats"
    (let [dir (str (fs/create-temp-dir {:prefix "theseus-v255-"}))
          p (str (fs/path dir "sample.edn"))]
      (try
        (spit p (pr-str {:k 42}))
        (aio/invalidate-edn-cache! p)
        (let [before (aio/cache-stats)
              v1 (aio/read-edn-cached p {})
              v2 (aio/read-edn-cached p {})
              after (aio/cache-stats)]
          (is (= {:k 42} v1 v2))
          (is (> (:hits after) (:hits before))))
        (finally
          (fs/delete-tree dir)))))
  (testing "workflow_kit file-outline, check-syntax, and search-and-read work inside run_workflow"
    (let [res (workflow/run-workflow!
               {:script "{:outline (file-outline \"src/bb_agent/stats.clj\")
                          :syntax (check-syntax [\"src/bb_agent/stats.clj\"])}"
                :description "v255 kit test"}
               {:workflow/call-tool (fn [tname _] {:tool/name tname :status :ok :output "ok"})})]
      (is (= :ok (:status res)) (:error/message res))
      (is (= :ok (get-in res [:result :outline :status])))
      (is (some #(= "print-all!" (:name %)) (get-in res [:result :outline :defs])))
      (is (true? (get-in res [:result :syntax 0 :ok?])))))
  (testing "progress_guard does not credit rolled-back edit-and-verify! as progress"
    (let [t0 1000000
          t1 (+ t0 (* 5 60 1000))
          tr0 (pg/new-tracker t0)
          obs (pg/observe-round tr0
                                [{:tool/name "run_workflow" :tool/args {}}]
                                [{:tool/name "run_workflow" :status :ok
                                  :result {:ok? false :rolled-back? true}
                                  :workflow/inner-calls [{:tool/name "edit_file"
                                                          :tool/args {:path "a.clj"}
                                                          :status :ok}]}]
                                {:now-ms t1})]
      (is (= t0 (:last-progress-ms (:tracker obs)))
          "rolled-back edit must not reset stagnant clock"))))

(deftest v283-progress-guard-inline-verify-check-build-and-batch-edits
  (testing "inline verify_cmd {:verify {:ok? true}} resets edit churn and stagnant clock"
    (let [t0 1000000
          t1 (+ t0 (* 7 60 1000))
          req {:tool/name "edit_file" :tool/args {:path "lsp.blood" :verify_cmd "blood check lsp.blood"}}
          fail-res {:tool/name "edit_file" :status :ok :verify {:ok? false :exit/code 1}}
          pass-res {:tool/name "edit_file" :status :ok :verify {:ok? true :exit/code 0}}
          after-9 (nth (iterate #(pg/observe-round (:tracker %) [req] [fail-res] {:now-ms t0})
                                {:tracker (pg/new-tracker t0)}) 9)
          ;; 10th edit passes inline verify_cmd -> must NOT fire :same-file-edit-churn or :stagnant-clock!
          r10 (pg/observe-round (:tracker after-9) [req] [pass-res] {:now-ms t1})]
      (is (= :ok (:verdict r10))
          "passing inline verify_cmd on 10th edit must not halt with :same-file-edit-churn")
      (is (= {} (:file-edits (:tracker r10))))
      (is (= t1 (:last-progress-ms (:tracker r10))))))
  (testing "inline verify_cmd {:verify {:ok? false}} still catches genuine churn"
    (let [req {:tool/name "edit_file" :tool/args {:path "a.blood" :verify_cmd "blood check a.blood"}}
          fail-res {:tool/name "edit_file" :status :ok :verify {:ok? false :exit/code 1}}
          after-9 (nth (iterate #(pg/observe-round (:tracker %) [req] [fail-res])
                                {:tracker (pg/new-tracker)}) 9)
          r10 (pg/observe-round (:tracker after-9) [req] [fail-res])]
      (is (= :synthesize (:verdict r10)))
      (is (= :same-file-edit-churn (:reason r10)))))
  (testing "shell check/build commands count as verified progress"
    (let [t0 1000000
          t1 (+ t0 (* 6 60 1000))
          tr0 (pg/new-tracker t0)
          obs (pg/observe-round tr0
                                [{:tool/name "shell" :tool/args {:cmd "blood check store_report.blood"}}]
                                [{:tool/name "shell" :status :ok}]
                                {:now-ms t1})]
      (is (= :ok (:verdict obs)))
      (is (= t1 (:last-progress-ms (:tracker obs))))))
  (testing "batch edit_file :files credits productive mutation and tracks every edited path"
    (let [t0 1000000
          t1 (+ t0 (* 4 60 1000))
          tr0 (pg/new-tracker t0)
          req {:tool/name "edit_file" :tool/args {:files [{:path "a.blood" :content "x"}
                                                          {:path "b.blood" :content "y"}]}}
          res {:tool/name "edit_file" :status :ok :batch? true :count 2}
          obs (pg/observe-round tr0 [req] [res] {:now-ms t1})]
      (is (= :ok (:verdict obs)))
      (is (= t1 (:last-progress-ms (:tracker obs))))
      (is (= {"a.blood" 1 "b.blood" 1} (:file-edits (:tracker obs)))))))

(deftest v284-malformed-large-write-tool-args-prescribe-split
  (let [res-edit (tool/handle-tool-request
                  {:tool/name "edit_file" :tool/args-malformed? true :tool/args {}}
                  {:cwd (System/getProperty "user.dir")})
        res-read (tool/handle-tool-request
                  {:tool/name "read_file" :tool/args-malformed? true :tool/args {}}
                  {:cwd (System/getProperty "user.dir")})]
    (is (= :error (:status res-edit)))
    (is (str/includes? (:error/message res-edit) "append? true")
        "oversized write/edit malformed JSON must instruct splitting instead of blind retry")
    (is (= :error (:status res-read)))
    (is (str/includes? (:error/message res-read) "retry this tool call with valid JSON"))))

(deftest v285-dsml-phantom-xml-detection-and-safe-synthesis-guard
  (let [dsml "<｜DSML｜ calls>\n<｜DSML｜ invoke name=\"shell\">\n<｜DSML｜ parameter name=\"cmd\">ls</｜DSML｜ parameter>\n</｜DSML｜ invoke>\n</｜DSML｜ calls>"
        pipe "<|tool_calls_section_begin|><|tool_call_begin|>shell"]
    (is (true? (trunc/phantom-xml-tool-call? dsml))
        "fullwidth DSML pseudo-tool blocks must be detected")
    (is (true? (trunc/phantom-xml-tool-call? pipe))
        "pipe-delimited tool_call_begin blocks must be detected")
    (is (= :phantom-xml (:kind (trunc/phantom-tool-signal dsml [] #{"shell"}))))
    (is (= "fallback-summary" (trunc/safe-synthesis-text dsml "fallback-summary"))
        "safe-synthesis-text must reject raw DSML markup in favor of fallback")
    (is (= "Clean summary." (trunc/safe-synthesis-text "  Clean summary.  " "fallback-summary")))))

(deftest v286-phantom-xml-self-heal-nudge-and-honest-exhaustion
  (let [nil-msg (loop-break/chain-exhausted-message nil 3 "" 1)
        tool-msg (loop-break/chain-exhausted-message "shell" 3 "shell {:cmd \"ls\"}" 1)]
    (is (str/includes? nil-msg "raw XML/DSML pseudo-tool markup")
        "nil tool-name must report phantom XML/DSML instead of empty backticks")
    (is (not (str/includes? nil-msg "``"))
        "never render empty backticks")
    (is (str/includes? tool-msg "`shell` repeated 3x"))
    (is (str/includes? tool-msg "dropped call: shell"))))

(deftest v287-write-file-and-append-refresh-read-state-for-subsequent-edit-file
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-v287-"}))
        p (str (fs/path dir "sample.blood"))
        cfg {:cwd dir :session/id "v287-sess" :approval/mode :auto}]
    (try
      (let [w1 (tool/handle-tool-request {:tool/name "write_file"
                                          :approval/policy :auto-all
                                          :tool/args {:path p :content "line1\nline2\n"}} cfg)
            w2 (tool/handle-tool-request {:tool/name "write_file"
                                          :approval/policy :auto-all
                                          :tool/args {:path p :content "line3\n" :append? true}} cfg)
            ed (tool/handle-tool-request {:tool/name "edit_file"
                                          :approval/policy :auto-all
                                          :tool/args {:path p :old_text "line3" :new_text "line3-fixed"}} cfg)]
        (is (= :ok (:status w1)))
        (is (= :ok (:status w2)))
        (is (= :ok (:status ed))
            (str "edit_file right after write_file + append must not trip stale-read guard: " (:error/message ed)))
        (is (= "line1\nline2\nline3-fixed\n" (slurp p))))
      (finally
        (fs/delete-tree dir)))))

(deftest v288-polyglot-shell-timeouts-and-append-seam-echo
  (is (= 180000 (shell-diag/smart-default-timeout-ms "/Users/moe/.blood/bin/blood --db /tmp/db check foo.blood" nil)))
  (is (= 180000 (shell-diag/smart-default-timeout-ms "cd /tmp/x && blood test foo.blood" nil)))
  (is (= 180000 (shell-diag/smart-default-timeout-ms "gleam test" nil)))
  (is (= 180000 (shell-diag/smart-default-timeout-ms "go test ./..." nil)))
  (is (nil? (shell-diag/smart-default-timeout-ms "ls -la" nil)))
  (let [dir (str (fs/create-temp-dir {:prefix "theseus-v288-"}))
        p (str (fs/path dir "seam.blood"))
        cfg {:cwd dir :session/id "v288-sess" :approval/mode :auto}]
    (try
      (tool/handle-tool-request {:tool/name "write_file" :approval/policy :auto-all
                                 :tool/args {:path p :content "a\nb\n"}} cfg)
      (let [w2 (tool/handle-tool-request {:tool/name "write_file" :approval/policy :auto-all
                                          :tool/args {:path p :content "c\nd\n" :append? true}} cfg)]
        (is (= 4 (:total-lines w2)))
        (is (= ["b" "c" "d"] (:tail-lines w2))))
      (finally
        (fs/delete-tree dir)))))

;; ---------------------------------------------------------------------------
;; Repeated-signature breaker (v2.127.0, issue #58)
;;
;; The aggregate error-ratio breaker needs a 10-call window; a turn re-running
;; the same broken script looked like normal progress until the 60-minute stall
;; guard fired. The same failure three times in a row is enough evidence.
;; ---------------------------------------------------------------------------

(defn- step
  "One progress-guard round: returns the verdict map (carrying :tracker for the next round)."
  [t req res now-ms]
  (pg/observe-round t [req] [res] {:now-ms now-ms}))

(deftest repeated-identical-errors-force-a-strategy-change
  (testing "three identical failures nudge; five synthesize"
    (let [req {:tool/name "run_workflow" :tool/args {:script "(+ 1"}}
          res {:tool/name "run_workflow" :status :error
               :error/message "Unbalanced delimiter: ( at line 3"}
          v1 (step (pg/new-tracker 0) req res 1000)
          v2 (step (:tracker v1) req res 2000)
          v3 (step (:tracker v2) req res 3000)
          v4 (step (:tracker v3) req res 4000)
          v5 (step (:tracker v4) req res 5000)]
      (is (= :ok (:verdict v1)) "one failure is noise")
      (is (= :ok (:verdict v2)) "two is not yet a streak")
      (is (= :nudge (:verdict v3)))
      (is (= :repeated-error-signature (:reason v3)))
      (is (false? (:escalate? v3)) "the nudge instructs, it does not kill the turn")
      (is (str/includes? (:message v3) "change approach"))
      (is (= :ok (:verdict v4)) "the same reason never nudges twice")
      (is (= :synthesize (:verdict v5)))
      (is (= :repeated-error-signature (:reason v5))
          "five identical failures escalate to synthesis"))))

(deftest a-different-failure-resets-the-streak
  (testing "alternating error messages never accumulate"
    (let [req {:tool/name "run_workflow" :tool/args {:script "(+ 1"}}
          err-a {:tool/name "run_workflow" :status :error :error/message "Unbalanced delimiter at line 3"}
          err-b {:tool/name "run_workflow" :status :error :error/message "Cannot resolve symbol: foo"}
          t1 (:tracker (pg/observe-round (pg/new-tracker 0) [req] [err-a] {:now-ms 1000}))
          t2 (:tracker (pg/observe-round t1 [req] [err-b] {:now-ms 2000}))
          v3 (pg/observe-round t2 [req] [err-a] {:now-ms 3000})]
      (is (= 1 (:err-sig-streak (:tracker v3))))
      (is (= :ok (:verdict v3))))))

(deftest a-successful-round-breaks-the-failure-streak
  (testing "a round with no error ends the chain"
    (let [req {:tool/name "run_workflow" :tool/args {:script "(+ 1"}}
          err {:tool/name "run_workflow" :status :error :error/message "boom"}
          ok {:tool/name "run_workflow" :status :ok :output "3"}
          t1 (:tracker (pg/observe-round (pg/new-tracker 0) [req] [err] {:now-ms 1000}))
          t2 (:tracker (pg/observe-round t1 [req] [ok] {:now-ms 2000}))
          v3 (pg/observe-round t2 [req] [err] {:now-ms 3000})]
      (is (= 0 (:err-sig-streak (:tracker (pg/observe-round t1 [req] [ok] {:now-ms 2000})))))
      (is (= 1 (:err-sig-streak (:tracker v3))))
      (is (= :ok (:verdict v3))))))

(deftest error-signatures-ignore-numbers-and-paths
  (testing "same shape means same failure"
    (is (= (pg/error-signature "run_workflow" "Unbalanced delimiter at line 42 in src/foo.clj")
           (pg/error-signature "run_workflow" "Unbalanced delimiter at line 7 in src/bar.clj")))
    (is (not= (pg/error-signature "run_workflow" "boom")
              (pg/error-signature "clj_edit" "boom")))
    (is (not= (pg/error-signature "run_workflow" "unbalanced delimiter")
              (pg/error-signature "run_workflow" "cannot resolve symbol"))))
  (testing "a moved source location is the same failure"
    (is (= (pg/error-signature "shell" "Syntax error at src/a.clj:42:7 unclosed paren")
           (pg/error-signature "shell" "Syntax error at src/a.clj:99:7 unclosed paren"))))
  (testing "different VALUES are different failures (so five distinct assertions cannot streak)"
    (is (not= (pg/error-signature "run_workflow" "expected: (= 1 2) actual: (not (= 1 2))")
              (pg/error-signature "run_workflow" "expected: (= 3 4) actual: (not (= 3 4))")))))

(deftest round-budget-cliff-fires-at-65-and-synthesises-at-90
  (let [req {:tool/name "read_file" :tool/args {:path "x.clj"}}
        res {:tool/name "read_file" :status :ok}
        step (fn [tracker] (pg/observe-round tracker [req] [res] {:opts {:max-tool-rounds 24} :now-ms 1000}))
        ;; 24-round budget -> nudge at ceil(15.6)=16, stop at ceil(21.6)=22
        after-15 (nth (iterate #(:tracker (step %)) (pg/new-tracker 0)) 15)
        nudge (step after-15)
        after-21 (nth (iterate #(:tracker (step %)) (:tracker nudge)) 5)
        stop (step after-21)]
    (is (= 15 (:rounds-total after-15)))
    (is (= :nudge (:verdict nudge)))
    (is (= :round-budget (:reason nudge)))
    (is (= 16 (:rounds-total (:tracker nudge))))
    (is (= :synthesize (:verdict stop)))
    (is (= :round-budget (:reason stop)))
    (is (= 22 (:rounds-total (:tracker stop))))))

(deftest round-budget-scales-with-max-tool-rounds
  (let [req {:tool/name "read_file" :tool/args {:path "x.clj"}}
        res {:tool/name "read_file" :status :ok}
        step (fn [t] (pg/observe-round t [req] [res] {:opts {:max-tool-rounds 120} :now-ms 1000}))
        after-77 (nth (iterate #(:tracker (step %)) (pg/new-tracker 0)) 77)
        nudge (step after-77)]
    ;; 120-round budget -> nudge at ceil(78)=78, so 77 rounds is still quiet
    (is (= :ok (:verdict (step (nth (iterate #(:tracker (step %)) (pg/new-tracker 0)) 76)))))
    (is (= :nudge (:verdict nudge)))
    (is (= 78 (:rounds-total (:tracker nudge))))))

(deftest round-budget-ladder-stands-down-while-a-plan-is-active
  (testing "the stagnant-plan ladder owns plan-active turns"
    (let [req {:tool/name "read_file" :tool/args {:path "x.clj"}}
          res {:tool/name "read_file" :status :ok}
          step (fn [t] (pg/observe-round t [req] [res]
                                        {:opts {:max-tool-rounds 24}
                                         :plan-active? true
                                         :now-ms 1000}))
          after-23 (nth (iterate #(:tracker (step %)) (pg/new-tracker 0)) 23)
          r24 (step after-23)]
      (is (= :ok (:verdict r24))))))

