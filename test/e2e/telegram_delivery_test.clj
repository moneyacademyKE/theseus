(ns e2e.telegram-delivery-test
  (:require [babashka.fs :as fs]
            [bb-agent.outbox :as outbox]
            [bb-agent.telegram-delivery :as delivery]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing use-fixtures]]))

(def telegram-config {:base-url "https://telegram.test" :token "TESTTOKEN"})

(use-fixtures :each
  (fn [f]
    (let [root (fs/create-temp-dir {:prefix "telegram-delivery-test-"})]
      (try
        (with-redefs [telegram-config (assoc telegram-config :outbox-root (str root))]
          (f))
        (finally (fs/delete-tree root))))))

(defn- response
  [status body]
  {:status status
   :body (if (string? body) body (json/generate-string body))})

(defn- scripted-transport
  [responses calls]
  (fn [url request]
    (swap! calls conj {:url url :request request})
    (let [next-response (first @responses)]
      (swap! responses #(vec (rest %)))
      next-response)))

(defn- request-bodies
  [calls]
  (mapv #(json/parse-string (get-in % [:request :body]) keyword) @calls))

(deftest a-notice-reuses-the-intent-persisted-before-its-failed-send
  (let [cfg telegram-config
        live-id (atom nil)
        payload (atom nil)
        opts {:thread-id 7 :reply-to-message-id 9
              :reply-markup {:inline_keyboard [[{:text "OK" :callback_data "ok"}]]}}
        queued (delivery/send-or-enqueue!
                cfg -1000123 "report ready"
                (assoc opts :transport
                       (fn [_ request]
                         (reset! live-id (get-in (first (outbox/pending cfg)) [:record :id]))
                         (reset! payload (json/parse-string (:body request) keyword))
                         (throw (ex-info "timed out" {})))))
        retry-calls (atom [])]
    (is (string? @live-id))
    (is (= {:ok true :queued? true :intent-id @live-id} queued))
    (is (= [@live-id] (mapv (comp :id :record) (outbox/pending cfg))))
    (is (= 9 (get-in @payload [:reply_parameters :message_id])))
    (is (= 1 (:sent (outbox/drain! cfg #(swap! retry-calls conj %)))))
    (is (= [{:id @live-id :method "sendMessage" :params @payload
             :routing {:chat-id -1000123 :thread-id 7}}]
           (mapv #(select-keys % [:id :method :params :routing]) @retry-calls)))
    (is (empty? (outbox/pending cfg)))))

(deftest terminal-notices-do-not-leave-a-retry
  (doseq [rejection [(response 403 {:ok false :description "Forbidden"})
                     (response 200 {:ok false :error_code 403 :description "Forbidden"})]]
    (is (thrown-with-msg? clojure.lang.ExceptionInfo #"terminal"
                          (delivery/send-or-enqueue! telegram-config 1 "notice"
                                                     {:transport (constantly rejection)})))
    (is (empty? (outbox/pending telegram-config)))))

(deftest identical-deliberate-notices-keep-distinct-intents-on-a-server-error
  (let [send #(delivery/send-or-enqueue! telegram-config 1 "notice"
                                         {:transport (constantly (response 503 {:ok false}))})
        a (send)
        b (send)]
    (is (every? :queued? [a b]))
    (is (not= (:intent-id a) (:intent-id b)))
    (is (= #{(:intent-id a) (:intent-id b)}
           (set (map (comp :id :record) (outbox/pending telegram-config)))))))

(deftest retry-after-is-bounded-and-routing-is-stable
  (testing "a short 429 waits once and then delivers"
    (let [responses (atom [(response 429 {:ok false
                                           :error_code 429
                                           :description "Too Many Requests"
                                           :parameters {:retry_after 2}})
                           (response 200 {:ok true :result {:message_id 9}})])
          calls (atom [])
          sleeps (atom [])
          result (delivery/send-message!
                  telegram-config -1001 "hello"
                  {:thread-id 4721
                   :reply-to-message-id 88
                   :transport (scripted-transport responses calls)
                   :sleep-fn #(swap! sleeps conj %)})
          bodies (request-bodies calls)]
      (is (= 2 (:attempts result)))
      (is (= [2000] @sleeps))
      (is (= 2 (count bodies)))
      (is (every? #(= 4721 (:message_thread_id %)) bodies))
      (is (every? #(= {:message_id 88} (:reply_parameters %)) bodies))))

  (testing "large windows are clamped and attempts terminate"
    (let [rate-limit (response 429 {:ok false
                                    :error_code 429
                                    :description "flood limited"
                                    :parameters {:retry_after 90}})
          responses (atom [rate-limit rate-limit rate-limit])
          calls (atom [])
          sleeps (atom [])]
      (try
        (delivery/send-message!
         telegram-config 42 "hello"
         {:transport (scripted-transport responses calls)
          :sleep-fn #(swap! sleeps conj %)})
        (is false "repeated rate limits must fail after bounded attempts")
        (catch Exception error
          (is (= :rate-limited (:failure/kind (ex-data error))))
          (is (= 3 (:attempts (ex-data error))))))
      (is (= [30000 30000] @sleeps))
      (is (= 3 (count @calls))))))

(deftest non-rate-limit-and-malformed-responses-fail-without-retry
  (doseq [[label terminal]
          [["HTTP rejection" (response 500 {:ok false :description "server error"})]
           ["Bot API rejection" (response 200 {:ok false
                                                :error_code 403
                                                :description "forbidden"})]
           ["malformed body" (response 200 "not-json")]]]
    (testing label
      (let [responses (atom [terminal])
            calls (atom [])
            sleeps (atom [])]
        (try
          (delivery/send-message!
           telegram-config 42 "hello"
           {:transport (scripted-transport responses calls)
            :sleep-fn #(swap! sleeps conj %)})
          (is false "terminal response must surface as an error")
          (catch Exception error
            (is (= :terminal (:failure/kind (ex-data error))))))
        (is (= 1 (count @calls)))
        (is (empty? @sleeps))))))

(deftest rejected-html-falls-back-once-to-plain-through-the-same-route
  (let [responses (atom [(response 400 {:ok false
                                         :error_code 400
                                         :description "Bad Request: can't parse entities"})
                         (response 200 {:ok true :result {:message_id 10}})])
        calls (atom [])
        results (delivery/send-html!
                 telegram-config -1001
                 "<b>bold</b> &amp; <a href=\"https://example.com\">link</a>"
                 {:thread-id 4721
                  :reply-to-message-id 88
                  :transport (scripted-transport responses calls)
                  :sleep-fn (fn [_])})
        [html plain] (request-bodies calls)]
    (is (= 1 (count results)))
    (is (= "HTML" (:parse_mode html)))
    (is (nil? (:parse_mode plain)))
    (is (= "bold & link (https://example.com)" (:text plain)))
    (is (= (select-keys html [:chat_id :message_thread_id :reply_parameters])
           (select-keys plain [:chat_id :message_thread_id :reply_parameters])))))

(deftest non-markup-failure-does-not-trigger-plain-fallback
  (let [responses (atom [(response 500 {:ok false :description "server error"})])
        calls (atom [])]
    (try
      (delivery/send-html!
       telegram-config 42 "<b>hello</b>"
       {:transport (scripted-transport responses calls)
        :sleep-fn (fn [_])})
      (is false "server failures must not masquerade as markup failures")
      (catch Exception error
        (is (= :terminal (:failure/kind (ex-data error))))))
    (is (= 1 (count @calls)))))

(deftest unrelated-http-400-does-not-trigger-plain-fallback
  (let [responses (atom [(response 400 {:ok false
                                         :error_code 400
                                         :description "Bad Request: chat not found"})
                         (response 200 {:ok true})])
        calls (atom [])]
    (try
      (delivery/send-html!
       telegram-config 42 "<b>hello</b>"
       {:transport (scripted-transport responses calls)
        :sleep-fn (fn [_])})
      (is false "destination failures must not retry as plain text")
      (catch Exception error
        (is (= "Bad Request: chat not found"
               (:failure/description (ex-data error))))))
    (is (= 1 (count @calls)))))

(deftest a-terminal-chunk-failure-stops-the-sequence
  (let [responses (atom [(response 500 {:ok false :description "server error"})])
        calls (atom [])]
    (try
      (delivery/send-html!
       telegram-config 42 (apply str (repeat 5000 "x"))
       {:transport (scripted-transport responses calls)
        :sleep-fn (fn [_])})
      (is false "later chunks must not send after terminal failure")
      (catch Exception error
        (is (:telegram/delivery? (ex-data error)))))
    (is (= 1 (count @calls)))))

(deftest editing-a-long-reply-delivers-the-overflow
  (testing "an edit carries chunk one; the tail follows as messages, not vanishes"
    (let [responses (atom [(response 200 {:ok true :result {:message_id 4242}})
                           (response 200 {:ok true :result {:message_id 4243}})
                           (response 200 {:ok true :result {:message_id 4244}})])
          calls (atom [])
          marks 900
          html (apply str (repeat marks "overflow "))
          delivered (delivery/edit-html-splitting!
                     telegram-config -1001 4242 html
                     {:transport (scripted-transport responses calls)
                      :sleep-fn (fn [_])})
          methods (mapv #(last (clojure.string/split (:url %) #"/")) @calls)
          texts (mapv :text (request-bodies calls))]
      (is (< 1 (count @calls)) "a body past one message needs more than one call")
      (is (= "editMessageText" (first methods))
          "chunk one replaces the stale reply in place")
      (is (every? #(= "sendMessage" %) (rest methods))
          "overflow chunks are sent as messages, never as further edits")
      (is (= (count @calls) (count delivered))
          "the return value counts every delivered chunk")
      (is (= marks (count (re-seq #"overflow" (apply str texts))))
          "every word survives — the tail is not dropped"))))
