(ns bb-agent.workflow-stdout-capture-test
  "Regression tests for Code Mode (`run_workflow`) stdout capture.
   Ensures `(println ...)` / `(prn ...)` / `(print ...)` inside a workflow
   script are captured into `:stdout` (and surfaced in `:output` when `:result`
   is nil) instead of being swallowed into the void."
  (:require [bb-agent.workflow :as wf]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest println-returning-nil-captures-stdout
  (testing "(println \"hello from workflow\") returns :ok with :stdout and surfaces it in :output"
    (let [res (wf/run-workflow! {:script "(println \"hello from workflow\")"} {})]
      (is (= :ok (:status res)))
      (is (nil? (:result res)) "preserve :result nil contract")
      (is (string? (:stdout res)))
      (is (str/includes? (:stdout res) "hello from workflow"))
      (is (str/includes? (str (:output res)) "hello from workflow")))))

(deftest println-with-return-value-preserves-both
  (testing "(do (println \"step 1\") {:count 42}) preserves :result and attaches :stdout"
    (let [res (wf/run-workflow! {:script "(do (println \"step 1\") {:count 42})"} {})]
      (is (= :ok (:status res)))
      (is (= {:count 42} (:result res)))
      (is (= "step 1\n" (:stdout res)))
      (is (= "{:count 42}" (:output res))))))

(deftest prn-and-print-are-captured
  (testing "(prn ...) and (print ...) are captured in order"
    (let [res (wf/run-workflow!
               {:script "(do (prn {:a 1}) (print \"done\") :ok)"}
               {})]
      (is (= :ok (:status res)))
      (is (= :ok (:result res)))
      (is (= "{:a 1}\ndone" (:stdout res))))))

(deftest silent-script-omits-stdout
  (testing "silent script (+ 1 2) omits :stdout key"
    (let [res (wf/run-workflow! {:script "(+ 1 2)"} {})]
      (is (= :ok (:status res)))
      (is (= 3 (:result res)))
      (is (not (contains? res :stdout)) "no :stdout bloat when nothing was printed")))
  (testing "whitespace-only output omits :stdout key"
    (let [res (wf/run-workflow! {:script "(do (print \"   \n  \") :ok)"} {})]
      (is (= :ok (:status res)))
      (is (= :ok (:result res)))
      (is (not (contains? res :stdout))))))

(deftest stdout-is-bounded-for-large-output
  (testing "excessive stdout is truncated to bounded length"
    (let [res (wf/run-workflow!
               {:script "(do (println (apply str (repeat 12000 \"x\"))) :ok)"}
               {})]
      (is (= :ok (:status res)))
      (is (= :ok (:result res)))
      (is (string? (:stdout res)))
      (is (< (count (:stdout res)) 8200))
      (is (str/includes? (:stdout res) "stdout truncated")))))

(deftest stdout-captured-on-error-after-print
  (testing "prints before a thrown exception are still captured on :error result"
    (let [res (wf/run-workflow!
               {:script "(do (println \"before boom\") (throw (ex-info \"boom\" {})))"}
               {})]
      (is (= :error (:status res)))
      (is (str/includes? (str (:stdout res)) "before boom")))))
