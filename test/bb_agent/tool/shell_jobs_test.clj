(ns bb-agent.tool.shell-jobs-test
  "Tests for `bb-agent.tool.shell-jobs/output!` early wakeup on new output,
   `:wait_for_exit` opt-out, and honest `:woke_on_output?` signaling."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.tool.shell-jobs :as shell-jobs]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [tmp (fs/create-temp-dir {:prefix "theseus-shell-jobs-"})]
    (try
      (shell-jobs/clear-recent-cache!)
      (with-redefs [config/home (fn [] tmp)]
        (f tmp))
      (finally
        (shell-jobs/clear-recent-cache!)
        (fs/delete-tree tmp)))))

(deftest output-wakes-early-on-new-stdout-test
  (with-temp-home
    (fn [home]
      (let [start (shell-jobs/start! "sleep 0.1; echo woke-line; sleep 15" (str home))
            id (:job/id start)]
        (try
          (is (= :running (:status start)))
          (let [t0 (System/currentTimeMillis)
                res (shell-jobs/output! {:id id :wait_ms 10000})
                elapsed (- (System/currentTimeMillis) t0)]
            (is (< elapsed 2000) (str "expected early wakeup <2000ms, got " elapsed "ms"))
            (is (= :running (:status res)))
            (is (= :running (:job/state res)))
            (is (true? (:woke_on_output? res)))
            (is (number? (:waited_ms res)))
            (is (< (:waited_ms res) 2000))
            (is (str/includes? (str (:stdout res)) "woke-line")))
          (finally
            (shell-jobs/kill! {:id id})))))))

(deftest output-wakes-early-on-new-stderr-test
  (with-temp-home
    (fn [home]
      (let [start (shell-jobs/start! "sleep 0.1; echo woke-err >&2; sleep 15" (str home))
            id (:job/id start)]
        (try
          (is (= :running (:status start)))
          (let [t0 (System/currentTimeMillis)
                res (shell-jobs/output! {:id id :wait_ms 10000})
                elapsed (- (System/currentTimeMillis) t0)]
            (is (< elapsed 2000) (str "expected early stderr wakeup <2000ms, got " elapsed "ms"))
            (is (= :running (:status res)))
            (is (= :running (:job/state res)))
            (is (true? (:woke_on_output? res)))
            (is (str/includes? (str (:stderr res)) "woke-err")))
          (finally
            (shell-jobs/kill! {:id id})))))))

(deftest output-wait-for-exit-ignores-early-output-test
  (with-temp-home
    (fn [home]
      (let [start (shell-jobs/start! "sleep 0.05; echo noisy-line; sleep 15" (str home))
            id (:job/id start)]
        (try
          (testing "keyword :wait_for_exit true waits out the budget"
            (let [t0 (System/currentTimeMillis)
                  res (shell-jobs/output! {:id id :wait_ms 1200 :wait_for_exit true})
                  elapsed (- (System/currentTimeMillis) t0)]
              (is (>= elapsed 1050) (str "expected wait >=1050ms, got " elapsed "ms"))
              (is (= :running (:status res)))
              (is (not (:woke_on_output? res)))))
          (testing "string key \"wait_for_exit\" true also waits out the budget"
            (let [t0 (System/currentTimeMillis)
                  res (shell-jobs/output! {:id id :wait_ms 900 "wait_for_exit" true})
                  elapsed (- (System/currentTimeMillis) t0)]
              (is (>= elapsed 750) (str "expected wait >=750ms, got " elapsed "ms"))
              (is (= :running (:status res)))
              (is (not (:woke_on_output? res)))))
          (finally
            (shell-jobs/kill! {:id id})))))))

(deftest output-exiting-job-does-not-flag-woke-on-output-test
  (with-temp-home
    (fn [home]
      (let [start (shell-jobs/start! "sleep 0.05; echo quick-done" (str home))
            id (:job/id start)
            res (shell-jobs/output! {:id id :wait_ms 3000})]
        (is (= :done (:status res)))
        (is (= :done (:job/state res)))
        (is (= 0 (:exit/code res)))
        (is (not (:woke_on_output? res)))
        (is (str/includes? (str (:stdout res)) "quick-done"))))))

(deftest output-preexisting-bytes-do-not-trigger-spurious-wake-test
  (with-temp-home
    (fn [home]
      (let [start (shell-jobs/start! "echo already-there; sleep 15" (str home))
            id (:job/id start)]
        (try
          (Thread/sleep 300)
          (let [t0 (System/currentTimeMillis)
                res (shell-jobs/output! {:id id :wait_ms 1000})
                elapsed (- (System/currentTimeMillis) t0)]
            (is (>= elapsed 850) (str "expected wait >=850ms on silent job, got " elapsed "ms"))
            (is (= :running (:status res)))
            (is (not (:woke_on_output? res)))
            (is (str/includes? (str (:stdout res)) "already-there")))
          (finally
            (shell-jobs/kill! {:id id})))))))
