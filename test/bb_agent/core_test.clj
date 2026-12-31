(ns bb-agent.core-test
  "The nudge feature: checkpoint nudges at :nudge-interval, and a final
   converge-NOW extension window instead of an instant Exceeded-tool-rounds
   death. Driven through the real run-turn! loop with a stubbed provider —
   the loop mechanics are the product under test, so tool dispatch is redef'd
   to a constant success and each tool call carries unique args (identical
   repeated calls are the loop guard's job, not this suite's)."
  (:require [babashka.fs :as fs]
            [bb-agent.circuit-breaker :as cb]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.plan]
            [bb-agent.provider :as provider]
            [bb-agent.retry :as retry]
            [bb-agent.session-journal :as journal]
            [bb-agent.session-ops :as session-ops]
            [bb-agent.tool :as tool]
            [bb-agent.turn-integrity :as ti]
            [bb-agent.workflow-helpers]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-temp-home [f]
  (let [home (str (fs/create-temp-dir {:prefix "core-nudge-"}) )]
    (try
      (with-redefs [config/home (fn [] home)]
        (f))
      (finally
        (fs/delete-tree home)))))

(def ^:private no-round-budget
  "Push the round-budget cliff rungs out of reach so these suites measure the loop
   mechanics they name (checkpoint nudges, the extension window, pruning) rather
   than the 65%/90% cliff — progress_guard_test owns that ladder."
  {:round-budget-nudge-ratio 99.0 :round-budget-stop-ratio 99.0})

(defn- drive-turn!
  "Run a turn whose model calls a unique tool for tool-rounds rounds, then
   answers 'done'. Returns [turn-or-throw captured-requests]."
  [{:keys [max-rounds nudge-interval nudge-final-rounds tool-rounds]}]
  (let [requests (atom [])
        rounds (atom 0)]
    (with-redefs [provider/complete
                  (fn [_provider request]
                    (swap! requests conj (:messages request))
                    (if (< (swap! rounds inc) (inc tool-rounds))
                      {:content nil
                       :tool/requests [{:tool/name "search"
                                        :approval/policy :auto-all
                                        :tool/args {"q" (str "round-" @rounds)}}]}
                      {:content "done"}))
                  tool/handle-tool-request
                  (fn [_req _cfg] {:status :ok :tool/result "ok"})]
      (let [cfg (cond-> {:provider :fake
                         :model "m"
                         :session/id (str "nudge-test-" (rand-int 1000000))
                         :max-tool-rounds max-rounds
                         :progress-guard no-round-budget
                         :react-ack false}
                  nudge-interval (assoc :nudge-interval nudge-interval)
                  nudge-final-rounds (assoc :nudge-final-rounds nudge-final-rounds))]
        [(try (core/run-turn! cfg "test prompt")
              (catch clojure.lang.ExceptionInfo e e))
         @requests]))))

(defn- all-text [requests]
  (str/join "\n" (mapcat #(map :content %) requests)))

(deftest final-nudge-extends-instead-of-killing
  (with-temp-home
   (fn []
     (let [[turn requests] (drive-turn! {:max-rounds 3
                                         :nudge-final-rounds 2
                                         :tool-rounds 4})]
       (is (not (instance? clojure.lang.ExceptionInfo turn))
           (str "the extension must let the turn land, got: "
                (when (instance? clojure.lang.ExceptionInfo turn) (ex-message turn))))
       (is (= "done" (:assistant/final turn)))
       (is (str/includes? (all-text requests) "Final 2 rounds")
           "the model must SEE the converge-NOW nudge")
       (is (str/includes? (all-text requests) "No new exploration"))))))

(deftest checkpoint-nudges-fire-at-the-interval
  (with-temp-home
   (fn []
     (let [[turn requests] (drive-turn! {:max-rounds 8
                                         :nudge-interval 3
                                         :nudge-final-rounds 2
                                         :tool-rounds 7})
           text (all-text requests)]
       (is (= "done" (:assistant/final turn)))
       (is (str/includes? text "used 3 of 8") "first checkpoint at the interval")
       (is (str/includes? text "used 6 of 8") "second checkpoint at 2x the interval")
       (is (not (str/includes? text "Final")) "no final nudge before exhaustion")))))

(deftest exhaustion-still-throws-after-the-extension
  (with-temp-home
   (fn []
     (let [[turn _requests] (drive-turn! {:max-rounds 2
                                          :nudge-final-rounds 1
                                          :tool-rounds 99})]
       (is (instance? clojure.lang.ExceptionInfo turn)
           "a model that never converges must still be stopped")
       (is (str/includes? (ex-message turn) "Exceeded tool rounds"))
       (is (true? (:final-nudge-used? (ex-data turn)))
           "the throw must report that the extension was already spent")))))

(deftest no-nudges-when-unconfigured
  (with-temp-home
   (fn []
     (let [[turn requests] (drive-turn! {:max-rounds 5 :tool-rounds 4})]
       (is (= "done" (:assistant/final turn)))
       (is (not (str/includes? (all-text requests) "Checkpoint"))
           "interval nudges stay off unless :nudge-interval is set")))))

(defn- drive-repeat-turn!
  "Run a turn whose model emits the SAME tool call repeat-rounds times, then
   answers 'done'. Returns [turn handler-call-count captured-requests]."
  [{:keys [repeat-rounds max-rounds] :or {max-rounds 8}}]
  (let [requests (atom [])
        handler-calls (atom 0)
        rounds (atom 0)]
    (with-redefs [provider/complete
                  (fn [_provider request]
                    (swap! requests conj (:messages request))
                    (if (< (swap! rounds inc) (inc repeat-rounds))
                      {:content nil
                       :tool/requests [{:tool/name "read_file"
                                        :approval/policy :auto-all
                                        :tool/args {:path "same.txt"}}]}
                      {:content "done"}))
                  tool/handle-tool-request
                  (fn [_req _cfg]
                    (swap! handler-calls inc)
                    {:tool/name "read_file" :status :ok :tool/result "file-bytes"})]
      [(core/run-turn! {:provider :fake
                        :model "m"
                        :session/id (str "loop-nudge-test-" (rand-int 1000000))
                        :max-tool-rounds max-rounds
                        :react-ack false}
                       "read the same file forever")
       @handler-calls
       @requests])))

(deftest repetition-nudge-skips-second-execution
  (with-temp-home
   (fn []
     (let [[turn handler-calls requests] (drive-repeat-turn! {:repeat-rounds 2})]
       (is (= "done" (:assistant/final turn))
           "the model heeds the nudge and answers")
       (is (= 1 handler-calls)
           "the identical repeat is NOT executed — the warning rides back as its result")
       (is (some #(= :repeat-cached (:loop-guard %)) (:tool/results turn))
           "the repeat is marked :loop-guard :repeat-cached in the turn record")
       (is (str/includes? (all-text requests) "Loop guard notice")
           "the model must SEE the warning")
       (is (str/includes? (all-text requests) "result will not change"))
       (is (str/includes? (all-text requests) "file-bytes")
           "and must get the data too — a repeat returns the result it already had, not an error that forces a third call to re-fetch it")))))

(deftest repetition-ladder-ends-at-the-kill-line
  (with-temp-home
   (fn []
     (let [[turn handler-calls _requests] (drive-repeat-turn! {:repeat-rounds 5})]
       (is (false? (:turn/ok turn)) "a model that ignores the nudge still loses the turn")
       (is (str/includes? (:assistant/final turn) "Loop guard")
           "the kill message names the guard")
       (is (= 1 handler-calls)
           "ladder: execute once, nudge once, kill before the third")))))

(defn- drive-empty-turn!
  "Run a turn whose model produces empty rounds (no content, no tools)
   empty-rounds times, then answers 'done'. Returns [turn captured-requests]."
  [{:keys [empty-rounds]}]
  (let [requests (atom [])
        rounds (atom 0)]
    (with-redefs [provider/complete
                  (fn [_provider request]
                    (swap! requests conj (:messages request))
                    (if (< (swap! rounds inc) (inc empty-rounds))
                      {:content nil}
                      {:content "done"}))]
      [(core/run-turn! {:provider :fake
                        :model "m"
                        :session/id (str "reason-nudge-test-" (rand-int 1000000))
                        :react-ack false}
                       "think out loud")
       @requests])))

(deftest reasoning-without-answering-gets-nudged-not-killed
  (with-temp-home
   (fn []
     (let [[turn requests] (drive-empty-turn! {:empty-rounds 1})]
       (is (= "done" (:assistant/final turn))
           "one empty round is a nudge, not a death")
       (is (not (false? (:turn/ok turn)))
           "the turn is not marked failed")
       (is (str/includes? (all-text requests) "no answer and no tool calls")
           "the model must SEE the converge warning")
       (is (str/includes? (all-text requests) (str "Empty round 1 of " (dec (long (deref (ns-resolve (quote bb-agent.core) (quote default-reasoning-nudge-threshold))))))))))))

(deftest persistent-empty-rounds-end-the-turn
  (with-temp-home
   (fn []
     (let [[turn _requests] (drive-empty-turn! {:empty-rounds 5})]
       (is (false? (:turn/ok turn)) "a stuck reasoner still loses the turn")
       (is (str/includes? (:assistant/final turn) "reasoning without answering")
           "the death message names the real cause")))))

;;; ── Vision chain + phantom text-call detection (v0.5.0 gap port) ──

(deftest vision-chain-transforms-only-image-turns
  (let [chain [{:provider "p1" :model "v1"} {:provider "p2" :model "v2"}]
        base {:provider :main :model "m" :provider/fallbacks [{:provider "fb" :model "g"}]}]
    (is (= base (#'core/vision-chain-cfg base)) "no images: unchanged")
    (is (= (assoc base :user/images ["x"])
           (#'core/vision-chain-cfg (assoc base :user/images ["x"])))
        "images but no chain: unchanged")
    (let [out (#'core/vision-chain-cfg (assoc base :user/images ["x"] :vision-chain chain))]
      (is (= :p1 (:provider out)) "chain head becomes the primary provider")
      (is (= "v1" (:model out)) "chain head's model serves first")
      (is (= [{:provider :p2 :model "v2"} {:provider "fb" :model "g"}]
             (:provider/fallbacks out))
          "chain tail prepends the generic fallbacks"))))

(deftest vision-chain-advances-on-head-failure
  (with-temp-home
   (fn []
     (let [requests (atom [])
           turn (with-redefs [provider/complete
                              (fn [_provider request]
                                (swap! requests conj request)
                                (if (= "v1" (:model request))
                                  (throw (ex-info "vision head is down" {:status 503}))
                                  {:content "saw it"}))]
                  (core/run-turn!
                   {:provider :fake-vh :model "m"
                    :session/id (str "vchain-" (rand-int 1000000))
                    :user/images ["img"]
                    :vision-chain [{:provider "fake-vh" :model "v1"}
                                   {:provider "fake-vh2" :model "v2"}]
                    :provider/fallbacks [{:provider "fake-fb" :model "g"}]
                    :retry {:max-attempts 1 :sleep (fn [_])}
                    :react-ack false}
                   "what is in this image?"))]
       (is (= ["v1" "v2"] (map :model @requests))
           "the dead vision head is tried once, then the chain advances")
       (is (= "saw it" (:assistant/final turn)))
       (is (= :fake-vh2 (:fallback/served-by turn))
           "the turn names the step that actually served")
       (is (= :fake-vh (get-in turn [:fallback/tried 0 :fallback/provider]))
           "the tried ledger names the dead head")))))

(deftest phantom-tool-text-detection
  (is (= "write_file" (#'core/phantom-tool-text "write_file")))
  (is (= "write_file" (#'core/phantom-tool-text "write_file({\"path\":\"x\"})")))
  (is (= "shell" (#'core/phantom-tool-text "shell {\"command\": \"ls\"}")))
  (is (nil? (#'core/phantom-tool-text "I will use write_file to save it"))
      "prose mentioning a tool is not a phantom call")
  (is (nil? (#'core/phantom-tool-text nil))))

(defn- drive-phantom-turn!
  "Model answers with `script` contents in order; returns [turn requests]."
  [script]
  (with-temp-home
    (fn []
      (let [requests (atom [])
            rounds (atom 0)]
        (with-redefs [provider/complete
                      (fn [_provider request]
                        (swap! requests conj (:messages request))
                        {:content (nth script (min @rounds (dec (count script))))
                         :round (swap! rounds inc)})]
          [(core/run-turn! {:provider :fake
                            :model "m"
                            :session/id (str "phantom-test-" (rand-int 1000000))
                            :react-ack false}
                           "test prompt")
           @requests])))))

(deftest phantom-text-call-gets-nudged-then-answered
  (let [[turn requests] (drive-phantom-turn! ["write_file" "here is the real answer"])]
    (is (= "here is the real answer" (:assistant/final turn))
        "the turn survives the phantom and lands the real answer")
    (is (= 1 (:turn/phantom-nudged turn)) "the nudge is recorded on the turn")
    (is (str/includes? (all-text requests) "not a tool call")
        "the nudge reached the model as a user message")))

(deftest persistent-phantom-text-is-eventually-accepted
  (let [[turn _] (drive-phantom-turn! ["write_file"])]
    (is (= "write_file" (:assistant/final turn))
        "past the threshold, the text is accepted as final — no infinite nudge loop")))

(deftest approval-mode-auto-all-approves-without-approver
  (testing ":approval/mode :auto-all replaces the default :ask — no human checkpoint"
    (with-redefs [tool/execute-tool-request (fn [_] {:status :ok :executed? true})]
      (is (= :ok (:status (tool/handle-tool-request
                           {:tool/name "shell" :tool/args {:cmd "true"}}
                           {:approval/mode :auto-all})))
          "default-ask tool executes with no approver present"))))

(deftest approval-mode-absent-preserves-baseline
  (testing "no mode configured — the ask gate still denies when no approver answers"
    (with-redefs [tool/execute-tool-request (fn [_] {:status :ok :executed? true})]
      (is (= :denied (:status (tool/handle-tool-request
                               {:tool/name "shell" :tool/args {:cmd "true"}}
                               {})))
          "baseline behavior unchanged: ask + silence = denied"))))

(deftest approval-mode-auto-safe-still-denies-unsafe
  (testing ":auto-safe approves only the safe set — shell stays denied"
    (with-redefs [tool/execute-tool-request (fn [_] {:status :ok :executed? true})]
      (is (= :denied (:status (tool/handle-tool-request
                               {:tool/name "shell" :tool/args {:cmd "true"}}
                               {:approval/mode :auto-safe})))
          "shell is not in safe-auto-tools")
      (is (= :ok (:status (tool/handle-tool-request
                           {:tool/name "read_file" :tool/args {:path "x"}}
                           {:approval/mode :auto-safe})))
          "read_file is in the safe set"))))

(deftest denied-round-returns-to-the-model
  (testing "a denied tool call is recoverable — it feeds back as a tool result"
    (with-temp-home
     (fn []
       (let [rounds (atom 0)]
         (with-redefs [provider/complete
                       (fn [_provider _request]
                         (if (= 1 (swap! rounds inc))
                           {:content nil
                            :tool/requests [{:tool/name "shell"
                                             :tool/args {:cmd "cat config.edn"}}]}
                           {:content "recovered without the denied call"}))
                       tool/handle-tool-request
                       (fn [req _cfg] (tool/deny-result req :dormant))]
           (let [turn (core/run-turn! {:provider :fake :model "m" :react-ack false}
                                      "read the config")]
             (is (= "recovered without the denied call" (:assistant/final turn)))
             (is (= 2 @rounds))
             (is (not (str/includes? (:assistant/final turn) "needs your approval"))))))))))

(deftest approval-denied-round-still-ends-the-turn
  (testing "the human-facing short-circuit survives: when every call is
            genuinely awaiting approval, burning more rounds is waste"
    (with-temp-home
     (fn []
       (let [rounds (atom 0)]
         (with-redefs [provider/complete
                       (fn [_provider _request]
                         (swap! rounds inc)
                         {:content nil
                          :tool/requests [{:tool/name "shell"
                                           :tool/args {:cmd (str "echo " @rounds)}}]})
                       tool/handle-tool-request
                       (fn [req _cfg] (tool/deny-result req))]
           (let [turn (core/run-turn! {:provider :fake :model "m" :react-ack false}
                                      "do the thing")]
             (is (str/includes? (:assistant/final turn) "needs your approval")
                 "the ask is reported to the human")
             (is (= 1 @rounds) "no further rounds burned while a human decides"))))))))

(deftest complete-retrying-preserves-concurrent-other-provider-breaker-state
  (let [br-var #'core/provider-breaker
        br-atom @br-var
        saved @br-atom]
    (try
      (reset! br-atom (cb/breaker 5 30))
      (with-redefs [retry/with-retries
                    (fn [opts _thunk]
                      ;; Simulate another provider updating the shared breaker concurrently
                      (swap! br-atom assoc-in [:statuses :provider-b]
                             {:state :open :failures 5 :tripped-at 200})
                      {:outcome :success
                       :value {:content "ok"}
                       :attempts 1
                       :breaker (assoc-in (:breaker opts)
                                          [:statuses (:breaker-key opts)]
                                          {:state :closed :failures 0})})]
        (#'core/complete-retrying {} :provider-a {:messages []})
        (is (= {:state :open :failures 5 :tripped-at 200}
               (get-in @br-atom [:statuses :provider-b]))
            "updating :provider-a must not clobber :provider-b's breaker state")
        (is (= {:state :closed :failures 0}
               (get-in @br-atom [:statuses :provider-a]))))
      (finally
        (reset! br-atom saved)))))

(deftest live-tool-loop-prunes-old-tool-results-when-over-budget
  (with-temp-home
    (fn []
      (let [requests (atom [])
            rounds (atom 0)
            fat-out (apply str (repeat 200 "z"))
            ;; Derive from the real retention window so retuning it can't silently
            ;; turn this test into a no-op (0 pruned = still "passing").
            keep (long (deref (ns-resolve 'bb-agent.core 'live-tool-keep-recent)))
            rounds-n (+ keep 2)]
        (with-redefs [provider/complete
                      (fn [_provider request]
                        (swap! requests conj (:messages request))
                        (let [r (swap! rounds inc)]
                          (if (<= r rounds-n)
                            {:content nil
                             :tool/requests [{:tool/name "search"
                                              :approval/policy :auto-all
                                              :tool/args {:path "a.txt" :query (str "q-" r)}}]}
                            {:content "done"})))
                      tool/handle-tool-request
                      (fn [req _cfg]
                        {:tool/name (:tool/name req)
                         :status :ok
                         :output (str "hit-" (get-in req [:tool/args :query]) " " fat-out)})]
          (let [turn (core/run-turn! {:provider :fake
                                      :model "m"
                                      :session/id "live-prune-test"
                                      :history-budget-chars 500
                                      ;; budget must clear the retention window (keep+2)
                                      ;; so the loop reaches its own done-round; the 65%/90%
                                      ;; cliff is exercised in progress_guard_test instead
                                      :max-tool-rounds (+ rounds-n 3)
                                      :progress-guard no-round-budget
                                      :react-ack false}
                                     "search repeatedly")
                last-req (last @requests)
                tool-msgs (filterv #(= :tool (:role %)) last-req)]
            (is (= "done" (:assistant/final turn)))
            (is (= rounds-n (count tool-msgs)))
            (is (str/starts-with? (:content (first tool-msgs)) "[tool pruned:")
                "oldest tool output is condensed to a 1-line breadcrumb mid-turn")
            (is (str/includes? (:content (last tool-msgs)) (str "hit-q-" rounds-n))
                "most recent tool output stays verbatim")))))))

(deftest read-only-tool-cache-reuses-results-and-invalidates-on-write
  (with-temp-home
    (fn []
      (let [handler-calls (atom [])
            rounds (atom 0)]
        (with-redefs [provider/complete
                      (fn [_provider _request]
                        (case (swap! rounds inc)
                          1 {:content nil
                             :tool/requests [{:tool/name "read_file"
                                              :approval/policy :auto-all
                                              :tool/args {:path "demo.txt"}}]}
                          2 {:content nil
                             :tool/requests [{:tool/name "read_file"
                                              :approval/policy :auto-all
                                              :tool/args {:path "demo.txt"}}]}
                          3 {:content nil
                             :tool/requests [{:tool/name "write_file"
                                              :approval/policy :auto-all
                                              :tool/args {:path "demo.txt" :content "updated"}}]}
                          4 {:content nil
                             :tool/requests [{:tool/name "read_file"
                                              :approval/policy :auto-all
                                              :tool/args {:path "demo.txt"}}]}
                          {:content "done"}))
                      tool/handle-tool-request
                      (fn [req _cfg]
                        (swap! handler-calls conj (:tool/name req))
                        (if (= "write_file" (:tool/name req))
                          {:tool/name "write_file" :status :ok :bytes 7}
                          {:tool/name "read_file" :status :ok :content (str "v-" (count @handler-calls))}))]
          (let [turn (core/run-turn! {:provider :fake
                                      :model "m"
                                      :session/id "read-cache-test"
                                      :loop-guard-threshold 6
                                      :loop-guard-nudge-threshold 5
                                      :max-tool-rounds 10
                                      :react-ack false}
                                     "read, read, write, read")]
            (is (= "done" (:assistant/final turn)))
            (is (= ["read_file" "write_file" "read_file"] @handler-calls)
                "second read served from cache; write invalidates cache so third read executes")
            (is (true? (:cached? (second (:tool/results turn)))))))))))


(deftest no-approver-denial-does-not-end-the-turn
  (testing "a detached lane has nobody to ask (session audit round 2, P2-9):
            a :no-approver denial must let the model continue, not park the
            turn waiting for a human who does not exist"
    (with-temp-home
     (fn []
       (let [rounds (atom 0)]
         (with-redefs [provider/complete
                       (fn [_provider _request]
                         (if (< (swap! rounds inc) 3)
                           {:content nil
                            :tool/requests [{:tool/name "shell"
                                             :tool/args {:cmd (str "echo " @rounds)}}]}
                           {:content "finished without it"}))
                       tool/handle-tool-request
                       (fn [req _cfg] (tool/deny-result req :no-approver))]
           (let [turn (core/run-turn! {:provider :fake :model "m" :react-ack false}
                                      "do the thing")]
             (is (= "finished without it" (:assistant/final turn))
                 "the model got the denial and kept working")
             (is (= 3 @rounds) "the loop did not short-circuit on the denial")
             (is (not (str/includes? (:assistant/final turn) "needs your approval"))))))))))

(deftest blank-final-reply-triggers-closing-summary-and-collapses-workflow-receipts
  (testing "synthesize-silent-receipt labels workflow descriptions and collapses consecutive repeats"
    (let [receipt (ti/synthesize-silent-receipt
                   {:tool/requests [{:tool/name "run_workflow" :tool/args {:description "Fetch ACX roundups"}}
                                    {:tool/name "run_workflow" :tool/args {}}
                                    {:tool/name "run_workflow" :tool/args {}}
                                    {:tool/name "run_workflow" :tool/args {}}]
                    :tool/results [{:tool/name "run_workflow" :status :ok}
                                   {:tool/name "run_workflow" :status :ok}
                                   {:tool/name "run_workflow" :status :ok}
                                   {:tool/name "run_workflow" :status :ok}]})]
      (is (str/includes? receipt "Workflow: Fetch ACX roundups — ok"))
      (is (str/includes? receipt "Workflow — ok (×3)"))))
  (testing "run-turn! runs a 1-shot closing-summary retry when the model finishes with blank prose after tools"
    (with-temp-home
      (fn []
        (let [calls (atom 0)]
          (with-redefs [provider/complete
                        (fn [_provider _request]
                          (case (swap! calls inc)
                            1 {:content nil
                               :tool/requests [{:tool/name "read_file" :tool/args {:path "a.clj"}}]}
                            2 {:content ""}
                            3 {:content "Built the ACX EPUB cleanly and verified 46 roundups."}
                            {:content "unexpected"}))
                        tool/handle-tool-request
                        (fn [req _cfg] {:tool/name (:tool/name req) :status :ok :output "ok"})]
            (let [turn (core/run-turn! {:provider :fake :model "m" :react-ack false
                                        :reasoning-nudge-threshold 1}
                                       "build the epub")]
              (is (= "Built the ACX EPUB cleanly and verified 46 roundups." (:assistant/final turn)))
              (is (true? (:turn/closing-summary-retried? turn)))
              (is (false? (:turn/synthesized-receipt? turn))))))))))

(deftest turn-start-seeds-active-plan-card-and-codemode-lists-beads
  (testing "an already-active session plan emits :plan/update at turn start so Plan Card & Flow progress stay live"
    (with-temp-home
      (fn []
        (let [events (atom [])
              sid "sess-active-plan-seed"]
          (bb-agent.plan/init-plan! sid "Seeded Plan" ["Step 1" "Step 2"] {})
          (with-redefs [provider/complete (fn [_ _] {:content "continued"})]
            (core/run-turn! {:provider :fake :model "m" :react-ack false
                             :session/id sid
                             :tools/mode :codemode
                             :reasoning-effort "high"
                             :status/emit #(swap! events conj %)}
                            "go"))
          (is (some #(= :plan/update (:status %)) @events)
              "turn start must emit :plan/update when an :active plan exists")
          (is (some #(and (= :effort/active (:status %)) (= :codemode (:tools-mode %))) @events)
              "turn start must emit :effort/active for live Flow Card badges")))))
  (testing "codemode-prompt-block documents Tier-1 workhorses and Tier-2 specialist index"
    (let [blk (bb-agent.workflow-helpers/codemode-prompt-block {:tools/mode :codemode})]
      (doseq [needle ["(t/beads" "(t/telegram-send-file" "(t/job-output" "(t/job-kill"
                      "(t/repo-map" "(t/git-log" "(t/session-search" "(t/read-session-turns"
                      "(t/web-search" "(t/browser-read" "(t/spawn-subagent" "tg_userbot"
                      "bb blood:scan" "bb blood:brain" "bb blood:graph"]]
        (is (str/includes? blk needle) (str "missing " needle " in codemode-prompt-block")))
      ;; guards-and-traps-block (59c56b0) intentionally expanded the cheat-sheet
      ;; to 6017 chars; the ceiling tracks its real size with headroom — a runaway
      ;; guard, not a style budget.
      (is (< (count blk) 6500) "cheat-sheet must stay compact (<6500 chars)"))))

(deftest reasoning-stall-steps-down-per-provider-max-effort
  (testing "when a provider pinned to :reasoning-effort \"max\" emits empty reasoning-only response, retry steps down to \"medium\" via :reasoning-effort/override"
    (with-temp-home
      (fn []
        (let [seen-efforts (atom [])]
          (with-redefs [provider/complete
                        (fn [_provider request]
                          (let [eff (get-in request [:provider/config :reasoning-effort])]
                            (swap! seen-efforts conj eff)
                            (if (= "max" eff)
                              {:content ""}
                              {:content "Recovered cleanly at medium effort."}))) ]
            (let [turn (core/run-turn! {:provider :opencrabs
                                        :model "combo"
                                        :providers {:opencrabs {:base-url "http://127.0.0.1:1/v1"
                                                                :api-key "k"
                                                                :reasoning-effort "max"}}
                                        :react-ack false}
                                       "go")]
              (is (= "Recovered cleanly at medium effort." (:assistant/final turn)))
              (is (= ["max" "medium"] @seen-efforts)))))))))

(deftest run-turn-throw-releases-run-state-choke-point-test
  (testing "a thrown turn must not leave the session :running or its pending entry behind"
    (with-temp-home
      (fn []
        (let [sid "leak-session-1"
              cc (ns-resolve 'bb-agent.core 'complete-chain)]
          (pending-turns/record-start! {:session/id sid :channel :telegram :prompt "hi"})
          (journal/set-run-state! sid :running)
          (is (thrown? Exception
                       (with-redefs-fn {cc (fn [_ _] (throw (ex-info "provider-exhausted" {})))}
                         #(core/run-turn! {:provider :fake :model "m" :react-ack false
                                           :session/id sid}
                                          "go"))))
          (is (= :idle (:run-state (session-ops/session-summary sid))))
          (is (nil? (pending-turns/get-entry sid))))))))
