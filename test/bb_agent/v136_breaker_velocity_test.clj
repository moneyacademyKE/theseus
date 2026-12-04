(ns bb-agent.v136-breaker-velocity-test
  "Red/Green TDD tests for v1.36.0 (ADR 0052):
   1. Per-tool runtime circuit breaker (Closed -> Open -> Half-Open -> Closed) wired into autonomy_wiring & /api/tool-breakers
   2. Cost-guard rolling 10-minute velocity burn-rate tracking & spike halt"
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.cost-guard :as cg]
            [bb-agent.tool-breaker :as tb]
            [bb-agent.usage :as usage]
            [bb-agent.web-http :as web-http]
            [bb-agent.web-routes :as routes]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.time Instant)))

(deftest tool-breaker-lifecycle-and-autonomy-wiring-and-http-route
  (tb/reset!)
  (try
    (testing "guarded-tool? covers external network and mcp_ tools, excludes local TDD tools"
      (is (true? (tb/guarded-tool? "web_search")))
      (is (true? (tb/guarded-tool? "browser_read")))
      (is (true? (tb/guarded-tool? "mcp_github_issue")))
      (is (false? (tb/guarded-tool? "shell")))
      (is (false? (tb/guarded-tool? "edit_file"))))
    (testing "3 consecutive failures trip circuit open; cooldown opens half-open probe; success closes it"
      (let [t0 1000000]
        (is (:allowed? (tb/allow? "web_search" {:now-ms t0})))
        (tb/record-outcome! "web_search" false {:now-ms (+ t0 100)})
        (tb/record-outcome! "web_search" false {:now-ms (+ t0 200)})
        (is (:allowed? (tb/allow? "web_search" {:now-ms (+ t0 250)})))
        (tb/record-outcome! "web_search" false {:now-ms (+ t0 300)})
        (let [blk (tb/allow? "web_search" {:now-ms (+ t0 1000)})]
          (is (false? (:allowed? blk)))
          (is (= :open (:state blk)))
          (is (pos? (:retry-in-ms blk))))
        (testing "pre-tool-gate blocks open external tool cleanly"
          (let [gate (aw/pre-tool-gate {:tool/name "web_search" :tool/args {:query "x"}}
                                       {:session/id "s-tb" :hooks/enabled? false
                                        :tool-breaker/now-ms (+ t0 1000)})]
            (is (true? (:blocked? gate)))
            (is (= :tool-breaker (:source gate)))
            (is (str/includes? (str/lower-case (:reason gate)) "circuit"))))
        (testing "GET /api/tool-breakers exposes live breaker snapshot"
          (with-redefs [web-http/authorized? (constantly true)]
            (let [resp (routes/handle-tool-breakers {:request-method :get :uri "/api/tool-breakers"})
                  body (json/parse-string (:body resp) true)]
              (is (= 200 (:status resp)))
              (is (map? (:breakers body)))
              (is (= 3 (get-in body [:breakers :web_search :failures]))))))
        (testing "after cooldown circuit enters half-open and closes on success"
          (let [probe (tb/allow? "web_search" {:now-ms (+ t0 70000)})]
            (is (true? (:allowed? probe)))
            (is (= :half-open (:state probe))))
          (tb/record-outcome! "web_search" true {:now-ms (+ t0 70100)})
          (let [ok (tb/allow? "web_search" {:now-ms (+ t0 70200)})]
            (is (true? (:allowed? ok)))
            (is (= :closed (:state ok)))))))
    (finally
      (tb/reset!))))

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
