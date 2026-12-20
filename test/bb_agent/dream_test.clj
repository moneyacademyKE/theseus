(ns bb-agent.dream-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.dream :as dream]
            [bb-agent.taste :as taste]
            [clojure.test :refer [deftest is testing]]))

(deftest dream-consolidates-recent-human-sessions-and-advances-watermark
  (let [home (str (fs/create-temp-dir {:prefix "theseus-v2210-dr-"}))
        sdir (fs/path home "state" "sessions")]
    (try
      (fs/create-dirs sdir)
      (spit (str (fs/path sdir "telegram-101.edn"))
            (pr-str [{:user/input "Always use babashka instead of python for scripts."
                      :assistant/final "Got it."}]))
      (spit (str (fs/path sdir "rsi-automated-1.edn"))
            (pr-str [{:user/input "Never use clojure" :assistant/final "ignored"}]))
      (with-redefs [config/home (constantly home)]
        (testing "dry-run previews without mutating stores or advancing watermark"
          (let [dry (dream/dream! {:dry-run? true})]
            (is (true? (:dream/dry-run? dry)))
            (is (= 1 (:dream/sessions-scanned dry)))
            (is (pos? (:dream/taste-signals dry)))
            (is (= 0 (:dream/taste-recorded dry)))
            (is (empty? (dream/load-state)))))
        (testing "live dream distills human sessions, skips automated logs, syncs profiles, and advances watermark"
          (let [now (+ (System/currentTimeMillis) 5000)
                live (dream/dream! {:now-ms now})
                st (dream/load-state)
                rules (taste/list-rules {})]
            (is (= 1 (:dream/sessions-scanned live)))
            (is (pos? (:dream/taste-recorded live)))
            (is (true? (:dream/taste-synced? live)))
            (is (true? (:dream/cryst-synced? live)))
            (is (= now (:last-run-ms st)))
            (is (= 1 (:runs st)))
            (is (some #(= :dream (:provenance %)) rules))
            (is (not-any? #(= "Never use clojure" (:rule %)) rules))
            (testing "second run with no newer sessions scans 0 files (idempotent watermark)"
              (let [second-run (dream/dream! {:now-ms (+ now 1000)})]
                (is (= 0 (:dream/sessions-scanned second-run)))
                (is (= 2 (:runs (dream/load-state)))))))))
      (finally
        (fs/delete-tree home)))))
