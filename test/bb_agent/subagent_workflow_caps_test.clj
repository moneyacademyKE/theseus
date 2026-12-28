(ns bb-agent.subagent-workflow-caps-test
  "Unit tests for Bottlenecks #3 & #6:
   - `bb-agent.subagent` default (5m) and ceiling (10m) wall-clock caps + structured timeout error
   - `bb-agent.workflow` default (2m) and ceiling (5m) wall-clock caps + smaller explicit `:timeout_ms` respect"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.subagent :as subagent]
            [bb-agent.workflow :as wf]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-home [f]
  (let [dir (fs/create-temp-dir {:prefix "theseus-caps-"})]
    (try
      (with-redefs [config/home (constantly (str dir))]
        (f dir))
      (finally
        (platform/delete-tree-safe! dir)))))

(deftest subagent-effective-timeout-bounds
  (testing "defaults to 5m (300000ms) and hard-caps at 10m (600000ms)"
    (is (= 300000 subagent/default-timeout-ms))
    (is (= 600000 subagent/max-timeout-ms))
    (is (= 300000 (subagent/effective-timeout-ms nil)))
    (is (= 300000 (subagent/effective-timeout-ms "not-a-number")))
    (is (= 600000 (subagent/effective-timeout-ms 1200000)))
    (is (= 600000 (subagent/effective-timeout-ms "9999999")))
    (is (= 45000 (subagent/effective-timeout-ms 45000)))
    (is (= 45000 (subagent/effective-timeout-ms "45000")))
    (is (= 50 (subagent/effective-timeout-ms 5))))
  (testing "respects cfg :subagent/timeout-ms fallback and clamps to remaining parent turn deadline"
    (is (= 180000 (subagent/effective-timeout-ms nil 180000)))
    (is (= 600000 (subagent/effective-timeout-ms nil 900000)))
    (is (= 90000 (subagent/effective-timeout-ms 90000 180000)))
    (is (= 12000 (subagent/effective-timeout-ms 300000 nil 12000)))
    (is (= 5000 (subagent/effective-timeout-ms 5000 nil 12000)))))

(deftest subagent-enforces-wall-clock-timeout-and-returns-structured-error
  (with-tmp-home
    (fn [dir]
      (let [seen-cfg (atom nil)
            slow-runner (fn [child-cfg _prompt]
                          (reset! seen-cfg child-cfg)
                          (Thread/sleep 2000)
                          {:assistant/final "too late" :turn/ok true})
            res (subagent/run-subagent!
                 {:prompt "Long blocking task" :timeout_ms 80}
                 {:cwd (str dir)
                  :subagent/runner slow-runner})]
        (is (= :error (:status res)))
        (is (= :timeout (:error/kind res)))
        (is (true? (:timed-out? res)))
        (is (true? (:executed? res)))
        (is (= 80 (:timeout-ms res)))
        (is (number? (:elapsed-ms res)))
        (is (>= (:elapsed-ms res) 70))
        (is (string? (:hint res)))
        (is (str/includes? (str/lower-case (:hint res)) "split"))
        (is (str/includes? (str/lower-case (str (:error/message res))) "timed out"))
        (is (number? (:turn/deadline-ms @seen-cfg)))
        (is (fn? (:turn/cancelled? @seen-cfg)))
        (is (true? ((:turn/cancelled? @seen-cfg)))
            "timeout must trip child cancellation callback")
        (let [ledger (edn/read-string (slurp (str (fs/path dir "state" "subagents.edn"))))]
          (is (= 1 (count ledger)))
          (is (= :failed (:subagent/status (first ledger))))
          (is (str/starts-with? (str (:subagent/reason (first ledger))) "timeout:")))))))

(deftest workflow-effective-timeout-bounds
  (testing "defaults to 2m (120000ms) and hard-caps at 5m (300000ms)"
    (is (= 120000 wf/default-timeout-ms))
    (is (= 300000 wf/max-timeout-ms))
    (is (= 120000 (wf/effective-timeout-ms nil)))
    (is (= 120000 (wf/effective-timeout-ms "bad")))
    (is (= 300000 (wf/effective-timeout-ms 600000)))
    (is (= 300000 (wf/effective-timeout-ms 900000)))
    (is (= 15000 (wf/effective-timeout-ms 15000)))
    (is (= 15000 (wf/effective-timeout-ms "15000")))
    (is (= 50 (wf/effective-timeout-ms 10))))
  (testing "clamps to remaining parent turn deadline when smaller"
    (is (= 25000 (wf/effective-timeout-ms 120000 25000)))
    (is (= 10000 (wf/effective-timeout-ms 10000 25000)))))

(deftest workflow-respects-explicit-smaller-timeout-and-returns-structured-timeout
  (testing "explicit smaller :timeout_ms fires promptly with structured timeout fields"
    (let [res (wf/run-workflow! {:script "(loop [] (recur))" :timeout_ms 80} {})]
      (is (= :error (:status res)))
      (is (= :timeout (:error/kind res)))
      (is (true? (:timed-out? res)))
      (is (= 80 (:timeout-ms res)))
      (is (number? (:elapsed-ms res)))
      (is (string? (:hint res)))
      (is (str/includes? (str/lower-case (str (:error/message res))) "timed out")))))
