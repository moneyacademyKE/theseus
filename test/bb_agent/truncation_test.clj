(ns bb-agent.truncation-test
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.provider :as provider]
            [bb-agent.rsi :as rsi]
            [bb-agent.truncation :as trunc]
            [bb-agent.usage :as usage]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest looks-truncated-mid-sentence-test
  (testing "detects mid-word / dangling clause / unclosed fence endings"
    (is (true? (trunc/looks-truncated-mid-sentence "Here is the fix, because the handler")))
    (is (true? (trunc/looks-truncated-mid-sentence "```clojure\n(defn foo [x]\n  (+ x 1)")))
    (is (true? (trunc/looks-truncated-mid-sentence "The result is:"))))

  (testing "cleanly terminated sentences and code blocks are not flagged"
    (is (false? (trunc/looks-truncated-mid-sentence "All tests pass.")))
    (is (false? (trunc/looks-truncated-mid-sentence "Done! Ready for Wave C?")))
    (is (false? (trunc/looks-truncated-mid-sentence "```clojure\n(+ 1 2)\n```")))
    (is (false? (trunc/looks-truncated-mid-sentence "")))
    (is (false? (trunc/looks-truncated-mid-sentence nil)))))

(deftest usage-gap-corroboration-test
  (testing "subtracts reasoning tokens before checking 2-char/token floor"
    (is (true? (trunc/usage-gap? "short" {:tokens/output 200 :tokens/reasoning 0})))
    (is (false? (trunc/usage-gap? "short" {:tokens/output 200 :tokens/reasoning 198}))
        "thinking-heavy turns must not fake a gap")
    (is (false? (trunc/usage-gap? "short" {:tokens/output 0})))))

(deftest continuation-nudge-and-degenerate-guard-test
  (testing "embeds verbatim tail anchor and forbids lone markup closure"
    (let [nudge (trunc/continuation-nudge "Some long preamble and then the handler crashed because" nil)]
      (is (str/includes? nudge "the handler crashed because"))
      (is (str/includes? nudge "---"))
      (is (str/includes? nudge "closing it alone does NOT count"))))

  (testing "flags degenerate continuations (empty, pure backticks/punct, or tail echo)"
    (is (true? (trunc/degenerate-continuation? "ended in `code" "`")))
    (is (true? (trunc/degenerate-continuation? "ended in ```clojure\n(foo" "```")))
    (is (true? (trunc/degenerate-continuation? "some text ending here" "ending here")))
    (is (false? (trunc/degenerate-continuation? "the handler crashed because" " the socket closed cleanly.")))))

(deftest self-heal-backoff-and-cutoff-detection-test
  (testing "self-heal-backoff-ms strictly increases across attempts and clamps to max-ms"
    (let [cfg {:self-heal {:base-ms 1000 :max-ms 5000}}]
      (is (= 1000 (trunc/self-heal-backoff-ms cfg 1)))
      (is (= 2000 (trunc/self-heal-backoff-ms cfg 2)))
      (is (= 4000 (trunc/self-heal-backoff-ms cfg 3)))
      (is (= 5000 (trunc/self-heal-backoff-ms cfg 4)))))

  (testing "stream-cut-off? detects stream cutoff, length limit, and mid-sentence nil finish"
    (is (true? (trunc/stream-cut-off? {:content "Part 1" :stream/cut-off? true})))
    (is (true? (trunc/stream-cut-off? {:content "Part 1" :finish/reason "length"})))
    (is (true? (trunc/stream-cut-off? {:content "Part 1" :finish/reason "max_tokens"})))
    (is (true? (trunc/stream-cut-off? {:content "The handler stopped because"})))
    (is (false? (trunc/stream-cut-off? {:content "pong"})))
    (is (false? (trunc/stream-cut-off? {:content "All done." :finish/reason "stop"}))))

  (testing "stitch-continuation joins seamlessly and deduplicates overlapping tail"
    (is (= "Hello world!" (trunc/stitch-continuation "Hello " "world!")))
    (is (= "Hello world!" (trunc/stitch-continuation "Hello wor" "world!")))))

(deftest sse-stream-premature-eof-and-io-error-flagged-test
  (testing "SSE stream ending without [DONE] or finish_reason is flagged :stream/cut-off? true"
    (let [payload "data: {\"choices\":[{\"delta\":{\"content\":\"Halfway through\"}}]}\n\n"
          is-stream (java.io.ByteArrayInputStream. (.getBytes payload "UTF-8"))
          res (#'provider/read-openai-sse-stream! is-stream 200 nil)]
      (is (= "Halfway through" (:content res)))
      (is (true? (:stream/cut-off? res)))))

  (testing "SSE stream ending cleanly with finish_reason=stop and [DONE] is not flagged"
    (let [payload (str "data: {\"choices\":[{\"delta\":{\"content\":\"Complete.\"},\"finish_reason\":\"stop\"}]}\n\n"
                       "data: [DONE]\n\n")
          is-stream (java.io.ByteArrayInputStream. (.getBytes payload "UTF-8"))
          res (#'provider/read-openai-sse-stream! is-stream 200 nil)]
      (is (= "Complete." (:content res)))
      (is (not (:stream/cut-off? res))))))

(deftest core-conversation-self-healing-with-increasing-backoff-test
  (let [tmp (str (fs/create-temp-dir {:prefix "trunc-self-heal-"}))
        calls (atom 0)
        sleeps (atom [])
        events (atom [])
        replies [{:role :assistant :content "Step one: prepare the table " :stream/cut-off? true :stream/cut-reason "eof"}
                 {:role :assistant :content "and wire the plunger, " :finish/reason "length"}
                 {:role :assistant :content "then pull to fire." :finish/reason "stop"}]]
    (try
      (with-redefs [config/home (constantly tmp)
                    provider/complete
                    (fn [_ _req]
                      (let [idx (dec (swap! calls inc))]
                        (nth replies idx)))]
        (let [turn (core/run-turn!
                    {:provider :fake
                     :model "fake-self-heal"
                     :session/id "test-self-heal"
                     :self-heal {:base-ms 100 :max-ms 1000 :max-attempts 3
                                 :sleep #(swap! sleeps conj %)}
                     :status/emit #(swap! events conj %)}
                    "Explain how to fire the plunger.")]
          (is (= 3 @calls) "resumed twice after premature cutoffs until clean stop")
          (is (= [100 200] @sleeps) "backoff strictly increased across self-heal attempts")
          (is (= 2 (count (filter #(= :turn/self-heal (:status %)) @events)))
              "emitted :turn/self-heal liveness events")
          (is (= "Step one: prepare the table and wire the plunger, then pull to fire."
                 (:assistant/final turn)))
          (is (true? (:turn/self-healed? turn)))
          (is (= 2 (:turn/self-heal-attempts turn)))))
      (finally
        (fs/delete-tree tmp)))))

(deftest usage-event-records-self-heal
  (testing "usage/event preserves self-heal metadata for stats/RSI"
    (let [ev (usage/event {:session-id "s-heal"
                           :provider :openai
                           :model "gpt-4o"
                           :prompt "hi"
                           :final "done"
                           :self-healed true
                           :self-heal-attempts 2})]
      (is (true? (:turn/self-healed? ev)))
      (is (= 2 (:turn/self-heal-attempts ev))))
    (let [clean (usage/event {:session-id "s-clean"
                              :provider :openai
                              :model "gpt-4o"
                              :prompt "hi"
                              :final "done"})]
      (is (nil? (:turn/self-healed? clean)))
      (is (nil? (:turn/self-heal-attempts clean))))))

(deftest rsi-digest-counts-self-heals
  (testing "rsi/digest surfaces top-level :self-heals count without mutating provider map shape"
    (let [d (rsi/digest [{:usage/event :turn :provider :openai :ok true :turn/self-healed? true :turn/self-heal-attempts 2}
                         {:usage/event :turn :provider :openai :ok true}])]
      (is (= 1 (:self-heals d)))
      (is (= {:turns 2 :ok 2 :fail 0 :fallback-hits 0}
             (get-in d [:providers :openai]))))))
