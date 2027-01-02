(ns bb-agent.armed-restart-test
  "Fixture tests for the durable armed restart (bd-78cb). No real
   launchctl, no real sleep, no real poller: every side effect is a
   closure over a fixture."
  (:require [bb-agent.armed-restart :as ar]
            [clojure.test :as t]))

(defn- fixture
  "A fake world: a pending journal that answers from a queue of booleans,
   a log that grows when the kick runs, and a clock we drive by hand."
  [{:keys [pending-answers log-lines]}]
  (let [pending (atom (vec pending-answers))
        lines (atom (vec log-lines))
        kicks (atom 0)
        clock (atom 0)]
    {:pending? (fn []
                 (if (empty? @pending)
                   false
                   (let [v (first @pending)] (swap! pending rest) v)))
     :log-lines (fn [] @lines)
     :kick (fn [] (swap! kicks inc) (swap! lines conj "theseus v9.9.9 booting"))
     :sleep-ms (fn [n] (swap! clock + (long n)))
     :now-ms (fn [] @clock)
     :kicks (fn [] @kicks)}))

(t/deftest never-kicks-while-pending-names-the-session
  (let [w (fixture {:pending-answers [true true true true true true true true]
                     :log-lines ["theseus v1.0.0 booting"]})
        res (ar/run-armed-restart
             {:pending? (:pending? w) :log-lines (:log-lines w) :kick (:kick w)
              :sleep-ms (:sleep-ms w) :now-ms (:now-ms w)
              :poll-ms 1000 :grace-ms 1000 :timeout-ms 5000})]
    (t/is (= 0 ((:kicks w)))
          "the poller must never be kicked while the pending journal names the session")
    (t/is (= :error (:status res)))
    (t/is (re-find #"TIMEOUT" (str (:error res))))))

(t/deftest a-pending-entry-that-reappears-during-the-grace-re-waits
  (let [w (fixture {:pending-answers [true false true false]
                    :log-lines ["theseus v1.0.0 booting"]})
        res (ar/run-armed-restart
             {:pending? (:pending? w) :log-lines (:log-lines w) :kick (:kick w)
              :sleep-ms (:sleep-ms w) :now-ms (:now-ms w)
              :poll-ms 1000 :grace-ms 1000 :timeout-ms 10000})]
    (t/is (= 1 ((:kicks w)))
          "the reappearing pending entry must resume the wait, not trigger a kick")
    (t/is (= :ok (:status res)))))

(t/deftest no-new-boot-line-is-a-nonzero-failure
  (let [w (fixture {:pending-answers [] :log-lines ["a" "b"]})
        res (ar/run-armed-restart
             {:pending? (:pending? w)
              :log-lines (fn [] ["a" "b"])
              :kick (fn [])
              :sleep-ms (:sleep-ms w) :now-ms (:now-ms w)
              :poll-ms 1000 :grace-ms 0 :timeout-ms 3000})]
    (t/is (= :error (:status res)))
    (t/is (re-find #"NO-NEW-BOOT-LINE pre=2" (str (:error res)))
          "the failure must name the pre-count, and no success may be claimed")
    (t/is (nil? (:boot-line-index res)))))

(t/deftest the-success-path-records-the-new-boot-line
  (let [w (fixture {:pending-answers [] :log-lines ["theseus v1.0.0 booting"]})
        res (ar/run-armed-restart
             {:pending? (:pending? w) :log-lines (:log-lines w) :kick (:kick w)
              :sleep-ms (:sleep-ms w) :now-ms (:now-ms w)
              :poll-ms 1000 :grace-ms 0 :timeout-ms 5000})]
    (t/is (= :ok (:status res)))
    (t/is (= 1 (:pre-count res)))
    (t/is (= 1 (:boot-line-index res))
          "the new boot line must be strictly after the pre-count")
    (t/is (re-find #"v9.9.9 booting" (str (:boot-line res))))))

(t/deftest a-pre-existing-boot-line-never-satisfies-the-check
  (let [w (fixture {:pending-answers [] :log-lines ["theseus v1.0.0 booting"]})
        res (ar/run-armed-restart
             {:pending? (:pending? w)
              :log-lines (fn [] ["theseus v1.0.0 booting"])
              :kick (fn [])
              :sleep-ms (:sleep-ms w) :now-ms (:now-ms w)
              :poll-ms 1000 :grace-ms 0 :timeout-ms 2000})]
    (t/is (= :error (:status res)))
    (t/is (re-find #"NO-NEW-BOOT-LINE pre=1" (str (:error res))))))

(t/deftest the-receipt-is-written-under-release-witnesses-not-reused-tmp
  (let [dir (str (ar/receipt-dir))]
    (t/is (re-find #"release-witnesses" dir))
    (t/is (not (re-find #"state/tmp" dir)))))

(t/deftest flag-parsing-refuses-a-malformed-flag
  (t/is (re-find #"needs a pending id" (str (:error (ar/parse-flags ["--session"])))))
  (t/is (re-find #"unknown flag" (str (:error (ar/parse-flags ["--nope"])))))
  (t/is (= "s1" (:session (ar/parse-flags ["--session" "s1"]))))
  (t/is (= 30 (:grace-sec (ar/parse-flags ["--grace-sec" "30"])))))
