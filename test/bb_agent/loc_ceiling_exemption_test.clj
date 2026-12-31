(ns bb-agent.loc-ceiling-exemption-test
  "The LOC-ceiling gate must grandfather deliberately, and only deliberately:
   an exemption freezes a file at its recorded size, so growth past it is red."
  (:require [bb-agent.certification :as cert]
            [clojure.test :refer [deftest is]]))

(deftest an-unexempted-file-over-the-ceiling-is-a-violation
  (let [res (cert/check-loc-ceiling ["src/bb_agent/repl.clj"] {})]
    (is (false? (:ok? res)))
    (is (= :not-exempted (:reason (first (:violations res)))))))

(deftest an-exempted-file-passes-while-it-stays-under-its-recorded-ceiling
  (let [res (cert/check-loc-ceiling ["src/bb_agent/repl.clj"] cert/loc-ceiling-exemptions)]
    (is (true? (:ok? res)) (pr-str (:violations res)))
    (is (= 1 (count (:exemptions res))))
    (is (= "bd-366c" (:debt-bead (first (:exemptions res)))))))

(deftest an-exemption-that-grows-past-its-recorded-ceiling-goes-red-again
  (let [ex {"src/bb_agent/repl.clj" {:reason "test" :debt-bead "bd-test" :max-loc 10}}
        res (cert/check-loc-ceiling ["src/bb_agent/repl.clj"] ex)]
    (is (false? (:ok? res)))
    (is (= :exemption-overgrown (:reason (first (:violations res)))))))

(deftest the-monitored-modules-are-grandfathered-not-hidden
  (let [res (cert/check-loc-ceiling cert/loc-ceiling-monitored)]
    (is (true? (:ok? res)) (pr-str (:violations res)))
    (is (= (count cert/loc-ceiling-monitored) (count (:exemptions res))))
    (is (every? :debt-bead (:exemptions res)))))