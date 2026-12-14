(ns bb-agent.v136-breaker-velocity-test
  "Red/Green TDD tests for v1.36.0 (ADR 0052):
   1. Per-tool runtime circuit breaker (Closed -> Open -> Half-Open -> Closed) wired into autonomy_wiring & /api/tool-breakers
   2. Cost-guard rolling 10-minute velocity burn-rate tracking & spike halt"
  (:require 
            [bb-agent.cost-guard :as cg]
            [bb-agent.usage :as usage]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.time Instant)))

(deftest cost-guard-velocity-burn-rate-spike-halt
  (let [now-ms 1800000000000
        ts (fn [delta-ms] (str (Instant/ofEpochMilli (+ now-ms delta-ms))))
        events [{:usage/event :turn :session/id "s1" :timestamp (ts (- (* 3 3600 1000))) :cost/usd 2.00}
                {:usage/event :turn :session/id "s1" :timestamp (ts (- (* 2 60 1000))) :cost/usd 1.20}
                {:usage/event :turn :session/id "s1" :timestamp (ts (- (* 1 60 1000))) :cost/usd 1.40}]]
    (with-redefs [usage/load-events (constantly events)]
      (testing "daily cap not exceeded ($4.60 / $25) but 10-min velocity ($2.60 / $2.50) triggers halt"
        (let [ev (cg/evaluate {:session/id "s1"
                               :now-ms now-ms
                               :cost-guard/daily-usd 25.0
                               :cost-guard/velocity-usd 2.50})]
          (is (= :halt (:status ev)))
          (is (= 2 (:velocity-turns ev)))
          (is (< (Math/abs (- 2.60 (double (:velocity-usd ev)))) 0.001))
          (is (= 2.50 (:velocity-cap-usd ev)))
          (is (str/includes? (str/lower-case (str (:reason ev))) "velocity")))))))
