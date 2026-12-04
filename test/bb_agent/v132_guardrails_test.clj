(ns bb-agent.v132-guardrails-test
  "Red/Green TDD tests for v1.32.0 (ADR 0048):
   1. Zero-loss tool output offload + exit-code tool repair hints
   2. Failure-signature doom-loop circuit breaker
   3. Real-time Cost Guard pre-turn/daily/session budget gate"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.cost-guard :as cg]
            [bb-agent.doom-loop :as dl]
            [bb-agent.provider :as provider]
            [bb-agent.state-hygiene :as hygiene]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.tool :as tool]
            [bb-agent.usage :as usage]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v132-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest zero-loss-tool-offload-and-exit-repair-hint
  (let [home (tmp-dir "offload")
        ws (tmp-dir "offloadws")]
    (with-redefs [config/home (constantly home)]
      (testing "verbose shell output offloads full raw text to 0600 file and stays state-hygiene clean"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell" :approval/policy :auto-all
                    :tool/args {:cmd "bb -e '(dotimes [i 450] (println (str \"line-\" i \"-0123456789abcdef\")))'"}}
                   {:session/id "s-off" :cwd ws :autonomy/record-in-tests? true})
              path (:aci/offload-path res)]
          (is (= :ok (:status res)))
          (is (true? (:aci/compressed? res)))
          (is (string? path))
          (is (fs/regular-file? path))
          (is (str/includes? (slurp path) "line-225-0123456789abcdef"))
          (is (str/includes? (:stdout res) path))
          (is (empty? (hygiene/violations (fs/path home "state"))))))
      (testing "non-zero shell exit attaches actionable exit-code repair hint"
        (let [res (tool/handle-tool-request
                   {:tool/name "shell" :approval/policy :auto-all
                    :tool/args {:cmd "nonexistent_cmd_xyz_132"}}
                   {:session/id "s-off" :cwd ws})]
          (is (= 127 (:exit/code res)))
          (is (string? (:aci/exit-hint res)))
          (is (str/includes? (str/lower-case (:aci/exit-hint res)) "127")))))))

(deftest doom-loop-failure-signature-breaker-unit-and-live-turn
  (testing "pure tracker nudges at 2 consecutive identical failure signatures, trips at 3, resets on :ok"
    (let [t0 (dl/new-tracker)
          r1 (dl/observe-results t0 [{:tool/name "shell" :status :error :error/message "boom at /tmp/a.clj line 12"}])
          r2 (dl/observe-results (:tracker r1) [{:tool/name "shell" :status :error :error/message "boom at /tmp/b.clj line 99"}])
          r3 (dl/observe-results (:tracker r2) [{:tool/name "shell" :status :error :error/message "boom at /tmp/c.clj line 42"}])
          r-ok (dl/observe-results (:tracker r2) [{:tool/name "shell" :status :ok :stdout "fixed"}])]
      (is (= :ok (:verdict r1)))
      (is (= :nudge (:verdict r2)))
      (is (string? (:nudge r2)))
      (is (= :trip (:verdict r3)))
      (is (= :ok (:verdict r-ok)))
      (is (= 0 (:streak (:tracker r-ok))))))
  (testing "core/run-turn! halts cleanly when 3 different commands hit the same failure signature"
    (let [home (tmp-dir "dl")
          ws (tmp-dir "dlws")
          round (atom 0)
          seen-msgs (atom [])]
      (with-redefs [config/home (constantly home)
                    provider/complete
                    (fn [_ req]
                      (let [n (swap! round inc)]
                        (swap! seen-msgs conj (:messages req))
                        {:role :assistant
                         :content ""
                         :tool/requests [{:tool/id (str "t" n)
                                          :tool/name "shell"
                                          :tool/args {:cmd (str "echo 'Assertion failed in /tmp/file" n ".clj' >&2; exit 1")}}]}))]
        (let [turn (core/run-turn! {:provider :fake
                                    :model "m"
                                    :session/id "s-dl"
                                    :cwd ws
                                    :approval/ask (constantly :approved)}
                                   "run tests")]
          (is (= 3 @round) "trips on 3rd consecutive identical failure signature")
          (is (true? (:turn/doom-loop? turn)))
          (is (str/includes? (str/lower-case (str (:assistant/final turn))) "doom"))
          (is (some #(str/includes? (str (:content %)) "same failure signature")
                    (nth @seen-msgs 2))))))))

(deftest cost-guard-enforces-budget-and-reports-honestly
  (let [home (tmp-dir "cg")
        ws (tmp-dir "cgws")]
    (with-redefs [config/home (constantly home)]
      (usage/append-event! {:usage/event :turn
                            :session/id "s-cg"
                            :provider :anthropic
                            :model "sonnet-4-6"
                            :tokens/input 100000
                            :tokens/output 100000
                            :tokens/total 200000
                            :cost/usd 1.80
                            :timestamp (str (java.time.Instant/now))})
      (testing "evaluates :ok, :warn (>=75%), and :halt (>=100%) against daily cap"
        (is (= :ok (:status (cg/evaluate {:cost-guard/daily-usd 5.0 :session/id "s-cg"}))))
        (is (= :warn (:status (cg/evaluate {:cost-guard/daily-usd 2.0 :session/id "s-cg"}))))
        (is (= :halt (:status (cg/evaluate {:cost-guard/daily-usd 1.5 :session/id "s-cg"})))))
      (testing "core/run-turn! blocks before provider call when daily budget exceeded unless overridden"
        (let [called (atom 0)]
          (with-redefs [provider/complete (fn [_ _] (swap! called inc) {:content "should not run"})]
            (let [halted (core/run-turn! {:provider :fake
                                          :model "m"
                                          :session/id "s-cg"
                                          :cwd ws
                                          :cost-guard/daily-usd 1.5}
                                         "expensive ask")]
              (is (zero? @called))
              (is (true? (:turn/cost-halted? halted)))
              (is (str/includes? (str/lower-case (str (:assistant/final halted))) "budget")))
            (let [overridden (core/run-turn! {:provider :fake
                                              :model "m"
                                              :session/id "s-cg"
                                              :cwd ws
                                              :cost-guard/daily-usd 1.5
                                              :cost-guard/override? true}
                                             "override ask")]
              (is (= 1 @called))
              (is (not (:turn/cost-halted? overridden)))))))
      (testing "/cost command formats live cost-guard status"
        (let [cmd (intake/chat-command "/cost")
              reply (intake/handle-chat-command cmd "s-cg" "/cost" nil nil)]
          (is (= :cost-guard cmd))
          (is (string? reply))
          (is (str/includes? (str/lower-case reply) "cost guard")))))))
