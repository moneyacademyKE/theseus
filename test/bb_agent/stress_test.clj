(ns bb-agent.stress-test
  (:require [bb-agent.stress :as stress]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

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

(deftest drawdown-measures-from-the-record-close
  (let [rows [{:date "2026-01-02" :close 100.0}
              {:date "2026-06-01" :close 200.0}
              {:date "2026-07-01" :close 170.0}]
        dd (stress/spx-drawdown rows)]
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

;; Yahoo chart/quote (the original source) 429s from this host as of
;; 2026-12-04, which is why the morning job posted "could not fetch VIX,
;; S&P 500". FRED's CSV is the durable close source; CNBC's quote service
;; covers the same-morning close FRED has not published yet, plus VIX3M
;; which FRED's graph endpoint refuses to serve.
(deftest cnbc-quote-parser
  (let [q (stress/cnbc-quote
           "{\"FormattedQuoteResult\":{\"FormattedQuote\":[{\"symbol\":\".SPX\",
             \"last\":\"7,405.98\",\"last_time\":\"2026-12-03\",
             \"previous_day_closing\":\"7,401.26\"}]}}")]
    (is (= 7405.98 (:last q)))
    (is (= "2026-12-03" (:date q)))
    (is (= 7401.26 (:previous-close q)))))

(deftest spx-drawdown-uses-window-high-and-live-close
  (testing "FRED's public CSV is a ~10-year window, so the record is the
            max inside that window — and today's close can arrive from the
            quote source before FRED prints it"
    (let [rows [{:date "2016-12-05" :value 2204.71}
                {:date "2026-10-06" :value 7818.93}
                {:date "2026-12-02" :value 7401.26}]
          spx (stress/spx-drawdown rows {:last 7405.98 :date "2026-12-03"})]
      (is (= 7818.93 (:high spx)))
      (is (= "2026-10-06" (:high-date spx)))
      (is (= 7405.98 (:last spx)))
      (is (= "2026-12-03" (:date spx)))
      (is (= 5.28 (:pct-below spx))))))

(deftest sources-no-longer-depend-on-yahoo
  (testing "the fetch that failed this morning must not name Yahoo anymore"
    (is (not (re-find #"yahoo" (str/lower-case stress/source-plan))))))

(deftest cnbc-quote-accepts-iso-timestamps
  (testing "live CNBC :last_time is ISO with timezone, not a bare session date"
    (let [q (stress/cnbc-quote
             "{\"FormattedQuoteResult\":{\"FormattedQuote\":[{\"symbol\":\".VIX3M\",\"last\":\"22.11\",\"last_time\":\"2026-12-04T13:05:01.000-0500\"}]}}")]
      (is (= 22.11 (:last q)))
      (is (= "2026-12-04" (:date q))))))
