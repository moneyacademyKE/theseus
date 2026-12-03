(ns bb-agent.stress-test
  (:require [bb-agent.stress :as stress]
            [clojure.test :refer [deftest is testing]])
  (:import [java.time LocalDate]))

(defn fired? [snap] (:any? (stress/tripped snap)))

(def calm
  {:hy {:value 3.60 :date "2026-11-30"}
   :vix {:close 19.38 :date "2026-12-01"}
   :vix3m {:close 20.88 :date "2026-12-01"}
   :spx {:last 6800.0 :high 7000.0 :high-date "2026-11-28" :pct-below 2.86}})

(deftest hy-tripwire
  (testing "above 4.5 trips, exactly 4.5 does not (owner said 'above')"
    (is (fired? (assoc-in calm [:hy :value] 4.51)))
    (is (not (fired? (assoc-in calm [:hy :value] 4.5))))
    (is (not (fired? (assoc-in calm [:hy :value] 4.49))))))

(deftest vix-tripwire
  (testing "closes above 30 trips; 30 itself is not a breach"
    (is (fired? (assoc-in calm [:vix :close] 30.01)))
    (is (not (fired? (assoc-in calm [:vix :close] 30.0))))))

(deftest vix3m-is-context-not-a-tripwire
  (testing "a VIX3M at 45 alone must not fire"
    (is (not (fired? (assoc-in calm [:vix3m :close] 45.0))))))

(deftest spx-tripwire
  (testing "more than 15% below the record close trips"
    (is (fired? (assoc-in calm [:spx :pct-below] 15.01)))
    (is (not (fired? (assoc-in calm [:spx :pct-below] 15.0))))
    (is (not (fired? (assoc-in calm [:spx :pct-below] 9.9))))))

(deftest yahoo-session-dates-are-exchange-local
  (testing "a timestamp stamped in the chart's exchange zone, not UTC"
    ;; 2026-12-01 15:00 CST is already 2026-12-02 in UTC. Labeling it by the
    ;; UTC date would invent a session that has not closed.
    (let [rows (stress/yahoo-closes
                {:chart {:result [{:meta {:exchangeTimezoneName "America/Chicago"}
                                   :timestamp [1796166000]
                                   :indicators {:quote [{:close [19.47]}]}}]}})]
      (is (= "2026-12-01" (:date (first rows)))))))

(deftest completed-close-never-reads-the-session-still-open
  (testing "before the cash close, today's forming bar is not a close"
    (let [rows [{:date "2026-12-01" :close 19.47}
                {:date "2026-12-02" :close 16.20}]]
      (is (= "2026-12-01" (:date (stress/completed-close rows (LocalDate/of 2026 12 2) false))))
      (is (= "2026-12-02" (:date (stress/completed-close rows (LocalDate/of 2026 12 2) true))))
      (is (= "2026-12-02" (:date (stress/completed-close rows (LocalDate/of 2026 12 6) false)))))))

(deftest drawdown-measures-from-the-record-close
  (let [rows [{:date "2026-01-02" :close 100.0}
              {:date "2026-06-01" :close 200.0}
              {:date "2026-07-01" :close 170.0}]
        dd (stress/spx-drawdown (stress/closes-by-day rows))]
    (is (= 200.0 (:high dd)))
    (is (= "2026-06-01" (:high-date dd)))
    (is (= 170.0 (:last dd)))
    (is (< 14.9 (:pct-below dd) 15.1))))

(deftest silence-is-the-product
  (testing "an all-clear prints nothing, so the schedule lane delivers nothing"
    (is (= "" (:out (stress/report calm [] false))))
    (is (zero? (:exit (stress/report calm [] false))))))

(deftest tripped-line-is-the-alert
  (let [{:keys [out exit]} (stress/report (assoc-in calm [:vix :close] 34.2) [] false)]
    (is (zero? exit))
    (is (re-find #"VIX" out))))

(deftest a-dead-series-is-not-a-calm-market
  (testing "missing HY data must speak and fail, never pass as all-clear"
    (let [{:keys [out exit]} (stress/report calm [:hy] false)]
      (is (= 1 exit))
      (is (re-find #"high-yield" out))))
  (testing "VIX3M is named in the alert but is not itself a tripwire"
    (is (zero? (:exit (stress/report calm [:vix3m] false))))))

(deftest fred-parser-skips-missing-observations
  (let [csv "observation_date,BAMLH0A0HYM2\n2026-11-27,3.68\n2026-11-28,.\n2026-11-30,3.60\n"
        rows (stress/fred-rows csv)]
    (is (= 2 (count rows)))
    (is (= {:date "2026-11-30" :value 3.60} (last rows)))))
