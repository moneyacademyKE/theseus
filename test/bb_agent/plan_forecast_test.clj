(ns bb-agent.plan-forecast-test
  "Red-first spec for the pure deadline forecast.

  Every input arrives inside the map, so the whole contract is checkable as
  plain data: no clock is stubbed, no IO is mocked, no global is reset."
  (:require [clojure.test :refer [deftest is testing]]
            [bb-agent.plan-forecast :as forecast]))

(def plan
  "Ten units of work, ten days of runway, a deadline comfortably ahead."
  {:remaining-work 10 :remaining-days 10 :deadline 100 :today 90 :missed 0})

(defn- per-day [m k] (get-in (forecast/forecast m) [k :per-day]))
(defn- feasible? [m] (:feasible? (forecast/forecast m)))

(deftest shape
  (testing "the answer is exactly the three promised keys"
    (is (= #{:before :after :feasible?} (set (keys (forecast/forecast plan)))))
    (is (= #{:per-day} (set (keys (:before (forecast/forecast plan))))))
    (is (= #{:per-day} (set (keys (:after (forecast/forecast plan))))))))

(deftest baseline-pace
  (testing "on schedule, before and after agree with the plan's own arithmetic"
    (is (= 1 (per-day plan :before)))
    (is (= 1 (per-day plan :after)))
    (is (true? (feasible? plan)))))

(deftest missed-days-raise-the-pace
  (testing "missed days are spent days: the same work lands in fewer"
    (let [m (assoc plan :missed 5)]
      (is (= 1 (per-day m :before)) "the original plan's pace does not move")
      (is (= 2 (per-day m :after)) "the pace now owed doubles")
      (is (> (per-day m :after) (per-day m :before)))
      (is (true? (feasible? m)))))
  (testing "more missed days, faster still"
    (is (> (per-day (assoc plan :missed 8) :after)
           (per-day (assoc plan :missed 5) :after)))))

(deftest deadline-passed-is-infeasible
  (testing "today past the deadline: infeasible, and no division by zero"
    (let [m (assoc plan :today 101 :missed 10)]
      (is (false? (feasible? m)))
      (is (= 0 (per-day m :after)) "no days left means no pace, not an exception")
      (is (number? (per-day m :after)))))
  (testing "every day already missed, deadline still ahead"
    (is (false? (feasible? (assoc plan :missed 10))))))

(deftest nothing-remaining-is-feasible
  (testing "zero work is feasible with a pace of zero"
    (let [m (assoc plan :remaining-work 0)]
      (is (true? (feasible? m)))
      (is (= 0 (per-day m :before)))
      (is (= 0 (per-day m :after)))))
  (testing "zero work stays feasible even past the deadline"
    (is (true? (feasible? (assoc plan :remaining-work 0 :today 999 :missed 99))))))

(deftest missed-cannot-make-days-negative
  (testing "more missed days than remaining days never divides by zero"
    (let [m (assoc plan :missed 25)]
      (is (false? (feasible? m)))
      (is (= 0 (per-day m :after)))
      (is (number? (per-day m :after))))))

(deftest pure-and-representation-agnostic
  (testing "same map, same answer — twice"
    (is (= (forecast/forecast plan) (forecast/forecast plan))))
  (testing "today and deadline only reach compare, so any comparable works"
    (let [m {:remaining-work 6 :remaining-days 3
             :today (java.time.LocalDate/of 2026 3 1)
             :deadline (java.time.LocalDate/of 2026 3 10)
             :missed 1}]
      (is (= 2 (per-day m :before)) "six units over three days of runway")
      (is (= 3 (per-day m :after)) "one day missed, so two remain")
      (is (true? (feasible? m)))))
  (testing "a map missing the optional keys is not a crash"
    (is (true? (feasible? {:remaining-work 0})))))
