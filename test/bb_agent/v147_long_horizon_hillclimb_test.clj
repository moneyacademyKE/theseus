(ns bb-agent.v147-long-horizon-hillclimb-test
  "v1.47.0 (ADR 0063) Red/Green TDD tests from ShellBench hillclimbing:
   1. Non-consecutive read_file calls interleaved with other files
      (read A -> read B -> read A -> read C -> read A) must NOT falsely trip
      the 3x identical-call loop guard on 180-file exploration tasks.
   2. Consecutive identical read_file calls (read A -> read A -> read A)
      MUST still trip the loop guard cleanly."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v147-" prefix "-")})))

(deftest non-consecutive-read-file-does-not-false-trip-loop-guard
  (testing "read A -> read B -> read A -> read C -> read A completes without loop-guard kill"
    (let [home (tmp-dir "nc-read")
          ws (tmp-dir "nc-read-ws")
          _ (spit (str ws "/a.txt") "alpha\n")
          _ (spit (str ws "/b.txt") "beta\n")
          _ (spit (str ws "/c.txt") "gamma\n")
          round (atom 0)]
      (try
        (with-redefs [config/home (constantly home)
                      provider/complete
                      (fn [_ _req]
                        (let [n (swap! round inc)]
                          (case n
                            1 {:role :assistant :content "" :tool/requests [{:tool/id "r1" :tool/name "read_file" :tool/args {:path "a.txt"}}]}
                            2 {:role :assistant :content "" :tool/requests [{:tool/id "r2" :tool/name "read_file" :tool/args {:path "b.txt"}}]}
                            3 {:role :assistant :content "" :tool/requests [{:tool/id "r3" :tool/name "read_file" :tool/args {:path "a.txt"}}]}
                            4 {:role :assistant :content "" :tool/requests [{:tool/id "r4" :tool/name "read_file" :tool/args {:path "c.txt"}}]}
                            5 {:role :assistant :content "" :tool/requests [{:tool/id "r5" :tool/name "read_file" :tool/args {:path "a.txt"}}]}
                            {:role :assistant :content "synthesized all three files" :tool/requests []})))]
          (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v147-nc"
                                      :cwd ws :approval/mode :auto-all}
                                     "cross-check a, b, and c")]
            (is (= "synthesized all three files" (:assistant/final turn)))
            (is (not= false (:turn/ok turn)))
            (is (= 6 @round))))
        (finally
          (fs/delete-tree home)
          (fs/delete-tree ws)))))

  (testing "consecutive read A -> read A -> read A still trips the loop guard"
    (let [home (tmp-dir "consec-read")
          ws (tmp-dir "consec-read-ws")
          _ (spit (str ws "/a.txt") "alpha\n")
          round (atom 0)]
      (try
        (with-redefs [config/home (constantly home)
                      provider/complete
                      (fn [_ _req]
                        (let [n (swap! round inc)]
                          {:role :assistant :content ""
                           :tool/requests [{:tool/id (str "r" n) :tool/name "read_file" :tool/args {:path "a.txt"}}]}))]
          (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v147-consec"
                                      :cwd ws :approval/mode :auto-all}
                                     "loop on a")]
            (is (false? (:turn/ok turn)))
            (is (str/includes? (str (:assistant/final turn)) "Loop guard"))))
        (finally
          (fs/delete-tree home)
          (fs/delete-tree ws))))))

(deftest graceful-max-rounds-synthesizes-final-answer-instead-of-crashing
  (testing "when :graceful-max-rounds? true and tool rounds exhaust, makes one tool-less synthesis call"
    (let [home (tmp-dir "gmr")
          ws (tmp-dir "gmr-ws")
          _ (spit (str ws "/a.txt") "data\n")
          calls (atom [])]
      (try
        (with-redefs [config/home (constantly home)
                      provider/complete
                      (fn [_ req]
                        (swap! calls conj {:tools (count (:provider/tools req))})
                        (if (empty? (:provider/tools req))
                          {:role :assistant :content "Graceful synthesis from gathered evidence." :tool/requests []}
                          {:role :assistant :content ""
                           :tool/requests [{:tool/id (str "t" (count @calls))
                                            :tool/name "read_file"
                                            :tool/args {:path (if (odd? (count @calls)) "a.txt" "a.txt")}}]}))]
          (let [turn (core/run-turn! {:provider :fake :model "m" :session/id "s-v147-gmr"
                                      :cwd ws :approval/mode :auto-all
                                      :max-rounds 2 :nudge-final-rounds 0
                                      :loop-guard-threshold 10 :loop-guard-nudge-threshold 9
                                      ;; the 65%/90% round-budget cliff would fire at round 2
                                      ;; and synthesize before graceful-max-rounds? runs;
                                      ;; push its rungs out of reach (progress_guard_test
                                      ;; + round_budget_cliff_test own that ladder)
                                      :progress-guard {:round-budget-nudge-ratio 99.0
                                                       :round-budget-stop-ratio 99.0}
                                      :graceful-max-rounds? true}
                                     "analyze")]
            (is (= "Graceful synthesis from gathered evidence." (:assistant/final turn)))
            (is (true? (:turn/max-rounds-synthesized? turn)))
            (is (= 0 (:tools (last @calls))) "final synthesis call passes empty tools []")))
        (finally
          (fs/delete-tree home)
          (fs/delete-tree ws))))))
