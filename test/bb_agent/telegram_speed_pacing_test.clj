(ns bb-agent.telegram-speed-pacing-test
  (:require [bb-agent.progress-guard :as pg]
            [bb-agent.telegram-flow :as flow]
            [clojure.test :refer [deftest is testing]]))

(deftest async-edit-interval-monotonic-step-up-and-long-turn-cap
  (testing "monotonic non-decreasing across low, mid, and high edit counts"
    (let [samples [0 1 5 10 11 20 30 31 45 46 60 61 100 250]
          intervals (mapv flow/async-edit-interval-ms samples)]
      (is (apply <= intervals)
          (str "expected monotonic non-decreasing pacing, got " intervals))))
  (testing "preserves pinned early/mid responsiveness and steps up on long turns"
    (is (= 400 (flow/async-edit-interval-ms nil)))
    (is (= 400 (flow/async-edit-interval-ms -3)))
    (is (= 400 (flow/async-edit-interval-ms 5)))
    (is (= 800 (flow/async-edit-interval-ms 20)))
    (is (= 1500 (flow/async-edit-interval-ms 45)))
    (is (>= (flow/async-edit-interval-ms 46) 2500)
        "sustained turns step up to >= 2500ms after edit 45")
    (is (>= (flow/async-edit-interval-ms 60) 2500))
    (is (>= (flow/async-edit-interval-ms 61) 4000)
        "long turns cap edit rate at >= 4000ms after edit 60")
    (is (>= (flow/async-edit-interval-ms 120) 4000))))

(deftest progress-guard-default-stagnant-thresholds-and-halt-behavior
  (testing "default wall-clock stall thresholds stay bounded (<= 8 min halt, 5 min nudge)"
    (let [{:keys [stagnant-clock-nudge-ms max-stagnant-ms pacing-nudge-ms]} pg/default-opts]
      (is (= 300000 stagnant-clock-nudge-ms))
      (is (= 480000 max-stagnant-ms))
      (is (= 600000 pacing-nudge-ms))
      (is (< stagnant-clock-nudge-ms max-stagnant-ms))
      (is (<= max-stagnant-ms 480000))))
  (testing "stagnant turn nudges at 5 min and halts via :synthesize at 8 min"
    (let [t0 1000000
          req {:tool/name "read_file" :tool/args {:path "src/bb_agent/telegram_flow.clj"}}
          ok {:tool/name "read_file" :status :ok}
          tr0 (pg/new-tracker t0)
          r-early (pg/observe-round tr0 [req] [ok] {:now-ms (+ t0 (* 4 60 1000))})
          r-nudge (pg/observe-round (:tracker r-early) [req] [ok] {:now-ms (+ t0 (* 5 60 1000))})
          r-halt (pg/observe-round (:tracker r-nudge) [req] [ok] {:now-ms (+ t0 (* 8 60 1000))})]
      (is (= :ok (:verdict r-early)))
      (is (= :nudge (:verdict r-nudge)))
      (is (= :stagnant-clock (:reason r-nudge)))
      (is (= :synthesize (:verdict r-halt)))
      (is (= :stagnant-clock (:reason r-halt)))
      (is (true? (:escalate? r-halt)))))
  (testing "repeated identical errors halt in 5 rounds without waiting for wall-clock stall"
    (let [req {:tool/name "shell" :tool/args {:cmd "bb test"}}
          err {:tool/name "shell" :status :error :error/message "exit 1: assertion failed"}
          rounds (rest (reductions (fn [acc i]
                                     (pg/observe-round (:tracker acc) [req] [err] {:now-ms (* i 1000)}))
                                   {:tracker (pg/new-tracker 0)}
                                   (range 1 6)))]
      (is (= :nudge (:verdict (nth rounds 2))))
      (is (= :repeated-error-signature (:reason (nth rounds 2))))
      (is (= :synthesize (:verdict (nth rounds 4))))
      (is (= :repeated-error-signature (:reason (nth rounds 4)))))))
