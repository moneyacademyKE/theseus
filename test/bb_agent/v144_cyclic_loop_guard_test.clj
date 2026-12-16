(ns bb-agent.v144-cyclic-loop-guard-test
  "v1.44.0 (ADR 0060) TDD tests:
   1. Read-resilient doom-loop breaker (preserves streak across read-only :ok rounds)
   2. Period-2 alternating cycle detector in tool-repeat (A -> B -> A -> B -> A -> B)
   3. Live core/run-turn! wiring for both read-interleaved doom loops and period-2 cycles
   4. state-hygiene allowlist includes what-changed.edn"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.doom-loop :as dl]
            [bb-agent.provider :as provider]
            [bb-agent.state-hygiene :as hygiene]
            [bb-agent.tool-repeat :as tr]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v144-" prefix "-")})))

(deftest doom-loop-preserves-streak-across-read-only-rounds
  (testing "read-only :ok rounds do not reset failure streak; mutating :ok resets it"
    (let [t0 (dl/new-tracker)
          r1 (dl/observe-results t0 [{:tool/name "shell" :status :error :error/message "boom at /tmp/a.clj:1"}])
          r-read1 (dl/observe-results (:tracker r1) [{:tool/name "read_file" :status :ok :content "x"}])
          r2 (dl/observe-results (:tracker r-read1) [{:tool/name "shell" :status :error :error/message "boom at /tmp/b.clj:2"}])
          r-grep (dl/observe-results (:tracker r2) [{:tool/name "grep" :status :ok :stdout "m"}])
          r3 (dl/observe-results (:tracker r-grep) [{:tool/name "shell" :status :error :error/message "boom at /tmp/c.clj:3"}])
          r-edit (dl/observe-results (:tracker r2) [{:tool/name "edit_file" :status :ok :edited? true}])]
      (is (= 1 (:streak (:tracker r-read1))) "read_file :ok preserves streak=1")
      (is (= :nudge (:verdict r2)) "second failure after read_file triggers nudge")
      (is (= 2 (:streak (:tracker r-grep))) "grep :ok preserves streak=2")
      (is (= :trip (:verdict r3)) "third failure after read-only interleaving trips breaker")
      (is (= 0 (:streak (:tracker r-edit))) "mutating edit_file :ok resets streak to 0"))))

(deftest tool-repeat-detects-period-2-alternating-cycles
  (testing "A -> B -> A -> B -> A -> B emits :nudge-now with :pattern :cycle-2 on 6th call"
    (let [t (tr/create-tracker)]
      (is (= :fresh (:verdict (tr/observe! t "read_file" {:path "a.clj"}))))
      (is (= :fresh (:verdict (tr/observe! t "shell" {:cmd "bb test"}))))
      (is (= :fresh (:verdict (tr/observe! t "read_file" {:path "a.clj"}))))
      (is (= :fresh (:verdict (tr/observe! t "shell" {:cmd "bb test"}))))
      (is (= :fresh (:verdict (tr/observe! t "read_file" {:path "a.clj"}))))
      (let [v6 (tr/observe! t "shell" {:cmd "bb test"})]
        (is (= :nudge-now (:verdict v6)))
        (is (= :cycle-2 (:pattern v6)))
        (is (= 3 (:count v6)))
        (is (string? (:nudge v6)))
        (is (str/includes? (str/lower-case (:nudge v6)) "alternating")))
      (let [v7 (tr/observe! t "read_file" {:path "a.clj"})
            v8 (tr/observe! t "shell" {:cmd "bb test"})]
        (is (not= :nudge-now (:verdict v7)))
        (is (not= :nudge-now (:verdict v8)) "nudges only once per alternating cycle run"))
      (tr/reset! t)
      (is (= :fresh (:verdict (tr/observe! t "read_file" {:path "a.clj"})))))))

(deftest live-core-turn-catches-read-interleaved-doom-loop-and-period-2-cycle
  (testing "fail -> read_file(a) -> fail -> read_file(b) -> fail trips doom-loop in core/run-turn!"
    (let [home (tmp-dir "dl-ro")
          ws (tmp-dir "dl-ro-ws")
          fa (str ws "/a.txt")
          fb (str ws "/b.txt")
          _ (spit fa "hello a\n")
          _ (spit fb "hello b\n")
          round (atom 0)]
      (with-redefs [config/home (constantly home)
                    provider/complete
                    (fn [_ _req]
                      (let [n (swap! round inc)]
                        (if (odd? n)
                          {:role :assistant :content ""
                           :tool/requests [{:tool/id (str "t" n) :tool/name "shell"
                                            :tool/args {:cmd (str "echo 'same fail /tmp/x" n ".clj' >&2; exit 1")}}]}
                          {:role :assistant :content ""
                           :tool/requests [{:tool/id (str "t" n) :tool/name "read_file"
                                            :tool/args {:path (if (= 2 n) fa fb)}}]})))]
        (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v144-ro"
                                    ;; Exercise the loop guard in classic mode. Auto-promotion
                                    ;; guards raw shell independently after the third round.
                                    :tools/auto-hybrid? false
                                    :cwd ws :approval/ask (constantly :approved)}
                                   "fix it")]
          (is (= 5 @round) "trips on round 5 (3rd identical failure across 2 read_file rounds)")
          (is (true? (:turn/doom-loop? turn)))))))

  (testing "period-2 A -> B -> A -> B -> A -> B injects cyclic loop nudge in core/run-turn!"
    (let [home (tmp-dir "cyc")
          ws (tmp-dir "cyc-ws")
          fa (str ws "/a.txt")
          fb (str ws "/b.txt")
          _ (spit fa "a\n")
          _ (spit fb "b\n")
          round (atom 0)
          seen-msgs (atom [])]
      (with-redefs [config/home (constantly home)
                    provider/complete
                    (fn [_ req]
                      (let [n (swap! round inc)]
                        (swap! seen-msgs conj (:messages req))
                        (cond
                          (<= n 6)
                          {:role :assistant :content ""
                           :tool/requests [{:tool/id (str "c" n)
                                            :tool/name "read_file"
                                            :tool/args {:path (if (odd? n) fa fb)}}]}
                          :else
                          {:role :assistant :content "changed approach" :tool/requests []})))]
        (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v144-cyc"
                                    :cwd ws :approval/ask (constantly :approved)
                                    :loop-guard-threshold 10 :loop-guard-nudge-threshold 9}
                                   "inspect")]
          (is (= "changed approach" (:assistant/final turn)))
          (is (some #(str/includes? (str/lower-case (str (:content %))) "alternating")
                    (nth @seen-msgs 6))
              "round 7 receives the period-2 alternating cycle nudge injected after round 6"))))))

(deftest state-hygiene-allows-what-changed-stamp
  (is (contains? hygiene/durable-entries "what-changed.edn")))
