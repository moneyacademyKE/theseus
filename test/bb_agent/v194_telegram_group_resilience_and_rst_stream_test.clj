(ns bb-agent.v194-telegram-group-resilience-and-rst-stream-test
  "Red/green TDD suite for v1.94.0 (ADR 0110):
   1. telegram-group-context/history-block bounds per-entry and total chars
      while preserving the newest entries in oldest-first order.
   2. error-classifier classifies HTTP/2 RST_STREAM / Protocol error / stream reset
      as retryable :infra.
   3. telegram-intake/notify-turn-failure! falls back to durable outbox enqueue
      when direct Telegram delivery times out."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.error-classifier :as ec]
            [bb-agent.outbox :as outbox]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-group-context :as gctx]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-presence :as presence]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest telegram-group-history-block-bounds-entry-and-total-size
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v194-gctx-"}))]
    (try
      (with-redefs [config/home (constantly tmp)]
        ;; Record 20 huge messages (~1,200 chars each = ~24,000 chars total)
        (dotimes [i 20]
          (gctx/record! -1004253270604
                        {:message-id (inc i)
                         :from (if (even? i) "moe" "assistant")
                         :text (str "msg-" (inc i) " " (apply str (repeat 200 "abcdef ")))}
                        :thread-id 161))
        (let [blk (gctx/history-block -1004253270604 999 :thread-id 161)]
          (is (string? blk))
          (is (<= (count blk) 3500)
              (str "history-block must be bounded (got " (count blk) " chars)"))
          (is (str/includes? blk "msg-20") "newest message must be retained")
          (is (not (str/includes? blk "msg-1 ")) "oldest messages evicted when over budget")))
      (finally
        (fs/delete-tree tmp)))))

(deftest error-classifier-treats-http2-rst-stream-as-retryable-infra
  (doseq [msg ["Received RST_STREAM: Protocol error"
               "HTTP/2 stream reset by server"
               "java.io.IOException: RST_STREAM received"
               "Protocol error on stream 7"
               "Channel closed unexpectedly"]]
    (let [c (ec/classify msg)]
      (is (= :infra (:kind c)) (str "expected :infra for: " msg))
      (is (true? (ec/retryable? c)) (str "expected retryable? for: " msg))))
  (testing "auth and logic errors remain non-retryable"
    (is (= :auth (:kind (ec/classify "401 Unauthorized"))))
    (is (false? (ec/retryable? (ec/classify "401 Unauthorized"))))
    (is (= :logic (:kind (ec/classify "400 invalid model"))))
    (is (false? (ec/retryable? (ec/classify "400 invalid model"))))))

(deftest notify-turn-failure-enqueues-to-outbox-on-telegram-timeout
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v194-ob-"}))
        tcfg {:token "test-token" :base-url "https://telegram.test"
              :outbox-root tmp :react-ack false}
        calls (atom 0)
        timeout (fn [& _]
                  (swap! calls inc)
                  (throw (ex-info "request timed out" {:timeout true})))]
    (try
      (with-redefs [delivery/default-runtime (assoc delivery/default-runtime :transport timeout)
                    presence/reaction-async! (constantly nil)]
        (#'intake/notify-turn-failure! tcfg -1004253270604 161 42
                                       (ex-info "All providers in fallback chain failed" {}))
        (is (= 1 @calls))
        (let [pending (outbox/pending tcfg)]
          (is (= 1 (count pending)) "failure notice must retain one durable intent on timeout")
          (let [rec (:record (first pending))]
            (is (= "sendMessage" (:method rec)))
            (is (= -1004253270604 (get-in rec [:params :chat_id])))
            (is (= 161 (get-in rec [:params :message_thread_id])))
            (is (= 42 (get-in rec [:params :reply_parameters :message_id])))
            (is (str/includes? (str (get-in rec [:params :text])) "Turn failed")))))
      (finally (fs/delete-tree tmp)))))
