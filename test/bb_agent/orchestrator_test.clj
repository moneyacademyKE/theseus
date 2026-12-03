(ns bb-agent.orchestrator-test
  "Red/green TDD suite for Moe's 6-phase autonomous operator orchestrator:
   gap-analysis -> implement -> dogfood-stress -> polish -> cleanup -> release."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.orchestrator :as orch]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- temp-home []
  (let [dir (str (fs/temp-dir) "/theseus-orch-" (random-uuid))]
    (fs/create-dirs dir)
    dir))

(deftest full-pipeline-runs-phases-in-order-and-skips-release-by-default
  (let [home (temp-home)
        seen (atom [])]
    (with-redefs [config/home (constantly home)]
      (let [res (orch/run!
                 "Harden WebSocket reconnection"
                 {:run-id "run-happy"
                  :max-stress-rounds 2
                  :release? false
                  :run-agent (fn [{:keys [phase round]}]
                               (swap! seen conj [phase round])
                               (if (= :dogfood-stress phase)
                                 {:ok? true :findings 0 :summary "0 findings"}
                                 {:ok? true :summary (str (name phase) " ok")}))
                  :run-gate (fn [_] {:ok? true :exit 0 :output "lint+tests green"})})]
        (is (= :done (:status res)))
        (is (= [[:gap-analysis 1]
                [:implement 1]
                [:dogfood-stress 1]
                [:polish 1]
                [:cleanup 1]]
               @seen))
        (is (= :skipped (get-in res [:phases :release :status])))
        (is (fs/exists? (:state-path res)))
        (is (fs/exists? (:report-path res)))
        (is (str/includes? (slurp (:report-path res)) "Harden WebSocket reconnection"))))))

(deftest stress-loop-iterates-until-clean-and-respects-budget-cap
  (let [home (temp-home)
        stress-rounds (atom 0)
        fix-rounds (atom 0)]
    (with-redefs [config/home (constantly home)]
      (testing "converges early when round 2 reports 0 findings"
        (let [res (orch/run!
                   "Stress test queues"
                   {:run-id "run-stress-converge"
                    :max-stress-rounds 3
                    :phases [:dogfood-stress]
                    :run-agent (fn [{:keys [role]}]
                                 (if (= "stress-fixer" role)
                                   (do (swap! fix-rounds inc)
                                       {:ok? true :summary "fixed 2 bugs"})
                                   (let [n (swap! stress-rounds inc)]
                                     {:ok? true
                                      :findings (if (= n 1) 2 0)
                                      :summary (if (= n 1) "found 2 bugs" "clean")})))
                    :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
          (is (= :done (:status res)))
          (is (= 2 @stress-rounds))
          (is (= 1 @fix-rounds))))
      (testing "caps at max-stress-rounds when findings persist"
        (let [rounds (atom 0)
              res (orch/run!
                   "Endless bugs"
                   {:run-id "run-stress-cap"
                    :max-stress-rounds 2
                    :phases [:dogfood-stress]
                    :run-agent (fn [{:keys [role]}]
                                 (when (= "stress-scout" role)
                                   (swap! rounds inc))
                                 {:ok? true :findings 3 :summary "still finding"})
                    :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
          (is (= :done (:status res)))
          (is (= 2 @rounds)))))))

(deftest verification-gate-triggers-self-heal-or-halts-honestly
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (testing "self-heals when gate fails once then passes"
        (let [gate-calls (atom 0)
              heals (atom 0)
              res (orch/run!
                   "Add feature X"
                   {:run-id "run-heal"
                    :phases [:implement]
                    :run-agent (fn [{:keys [role]}]
                                 (when (= "gate-healer" role) (swap! heals inc))
                                 {:ok? true :summary "done"})
                    :run-gate (fn [_]
                                (if (= 1 (swap! gate-calls inc))
                                  {:ok? false :exit 1 :output "1 kondo warning"}
                                  {:ok? true :exit 0 :output "0 errors, 0 warnings"}))})]
          (is (= :done (:status res)))
          (is (= 1 @heals))
          (is (= 2 @gate-calls))))
      (testing "halts with :gate-failed when self-heal cannot clear gate"
        (let [res (orch/run!
                   "Broken feature"
                   {:run-id "run-gate-fail"
                    :phases [:implement :polish]
                    :run-agent (fn [_] {:ok? true :summary "attempted"})
                    :run-gate (fn [_] {:ok? false :exit 1 :output "syntax error"})})]
          (is (= :gate-failed (:status res)))
          (is (= :implement (:failed-phase res)))
          (is (nil? (get-in res [:phases :polish]))))))))

(deftest durable-checkpoint-resume-skips-completed-phases
  (let [home (temp-home)
        seen (atom [])]
    (with-redefs [config/home (constantly home)]
      ;; Seed a state file simulating a crash right after :implement
      (let [state-dir (fs/path home "state" "orchestrator")
            state-file (str (fs/path state-dir "run-crash.edn"))]
        (fs/create-dirs state-dir)
        (spit state-file
              (pr-str {:run-id "run-crash"
                       :goal "Survive crash mid-orchestration"
                       :status :running
                       :release? false
                       :max-stress-rounds 1
                       :phases {:gap-analysis {:status :done :summary "gap done"}
                                :implement {:status :done :summary "impl done"}}}))
        (let [res (orch/resume!
                   "run-crash"
                   {:run-agent (fn [{:keys [phase]}]
                                 (swap! seen conj phase)
                                 {:ok? true :findings 0 :summary (str (name phase) " ok")})
                    :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
          (is (= :done (:status res)))
          (is (= [:dogfood-stress :polish :cleanup] @seen)))))))

(deftest generate-workflow-script-produces-valid-clojure
  (let [script (orch/generate-workflow-script "Build feature Z" {:max-stress-rounds 2 :release? false})]
    (is (string? script))
    (is (str/includes? script "gap-analysis"))
    (is (str/includes? script "dogfood-stress"))
    (is (str/includes? script "Build feature Z"))
    (is (some? (edn/read-string (str "[" script "]"))) "emitted script parses cleanly as Clojure forms")))

;; ── v1.8.0 Control Plane Tests ───────────────────────────────────────────────

(deftest request-stop-cancels-cooperatively-between-phases
  (let [home (temp-home)
        seen (atom [])]
    (with-redefs [config/home (constantly home)]
      (let [res (orch/run!
                 "Long autonomous refactor"
                 {:run-id "run-cancel"
                  :run-agent (fn [{:keys [phase]}]
                               (swap! seen conj phase)
                               (when (= :gap-analysis phase)
                                 (orch/request-stop! "run-cancel"))
                               {:ok? true :summary (str (name phase) " ok")})
                  :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
        (is (= :canceled (:status res)))
        (is (= [:gap-analysis] @seen))))))

(deftest list-runs-and-recoverable-runs-tolerate-poison-files
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (let [dir (fs/path home "state" "orchestrator")]
        (fs/create-dirs dir)
        (spit (str (fs/path dir "corrupt.edn")) "{not valid edn")
        (spit (str (fs/path dir "r1.edn"))
              (pr-str {:run-id "r1" :goal "first" :status :done :started/at "2026-12-03T01:00:00Z"}))
        (spit (str (fs/path dir "r2.edn"))
              (pr-str {:run-id "r2" :goal "second" :status :running :started/at "2026-12-03T02:00:00Z"}))
        (let [all (orch/list-runs)
              rec (orch/recoverable-runs)]
          (is (= ["r2" "r1"] (mapv :run-id all)))
          (is (= ["r2"] (mapv :run-id rec))))))))

(deftest launch-async-isolates-failing-notifier-and-completes
  (let [home (temp-home)
        done-p (promise)
        notified (atom [])]
    (with-redefs [config/home (constantly home)]
      (let [{:keys [run-id future]}
            (orch/launch-async!
             "Async test goal"
             {:run-id "run-async-1"
              :phases [:gap-analysis :implement]
              :on-phase (fn [ev]
                          (swap! notified conj (:phase ev))
                          (when (= :gap-analysis (:phase ev))
                            (throw (ex-info "telegram down" {}))))
              :on-complete (fn [res] (deliver done-p res))
              :run-agent (fn [{:keys [phase]}] {:ok? true :summary (str (name phase) " ok")})
              :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})
            res (deref done-p 5000 :timeout)]
        (is (= "run-async-1" run-id))
        (is (some? future))
        (is (= :done (:status res)))
        (is (= [:gap-analysis :implement] @notified))))))

(deftest handle-command-routes-status-stop-and-launch
  (let [home (temp-home)
        launched (atom nil)]
    (with-redefs [config/home (constantly home)
                  orch/launch-async! (fn [goal opts]
                                       (reset! launched [goal opts])
                                       {:run-id "orch-demo-1" :goal goal})]
      (is (str/includes? (orch/handle-command! "/orchestrate status" {}) "No orchestrator runs"))
      (let [reply (orch/handle-command! "/orchestrate Harden retries" {:chat-id -1001 :thread-id 8})]
        (is (str/includes? reply "orch-demo-1"))
        (is (= "Harden retries" (first @launched)))))))

(deftest orchestrator-rejects-path-traversal-run-ids
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (is (false? (orch/valid-run-id? "../config")))
      (is (false? (orch/valid-run-id? "a/b")))
      (is (true? (orch/valid-run-id? "run-valid_123")))
      (is (nil? (orch/load-state "../config")))
      (is (nil? (orch/request-stop! "../config"))))))

(deftest orchestrator-attaches-run-timing-metrics
  (let [home (temp-home)]
    (with-redefs [config/home (constantly home)]
      (let [res (orch/run!
                 "Timing check"
                 {:run-id "run-timing-1"
                  :phases [:gap-analysis :implement]
                  :run-agent (fn [{:keys [phase]}]
                               (Thread/sleep 5)
                               {:ok? true :summary (str (name phase) " ok")})
                  :run-gate (fn [_] {:ok? true :exit 0 :output "ok"})})]
        (is (= :done (:status res)))
        (is (map? (:timing res)))
        (is (>= (get-in res [:timing :execution-ms]) 0))
        (is (>= (get-in res [:timing :wall-ms]) (get-in res [:timing :execution-ms])))
        (is (>= (get-in res [:timing :waiting-ms]) 0))
        (is (false? (get-in res [:timing :executing?])))))))
