(ns bb-agent.provider-max-tokens-test
  "Locks the outbound payload contract for openai-compatible completions:
  every request must carry an explicit max_tokens so the gateway's failover
  chain does not fall into the no-cap path that failed in the long-generation
  probe (state/reports/2026-12-06-gateway-long-generation-probe.md)."
  (:require [babashka.http-client :as http]
            [bb-agent.provider :as provider]
            [clojure.test :refer [deftest is testing]]))

(def ^:private base-config
  {:base-url "http://127.0.0.1:1/v1"
   :api-key "test-key"
   :timeout-ms 1000})

(def ^:private stub-body
  (str "{\"choices\":[{\"message\":{\"role\":\"assistant\","
       "\"content\":\"pong\"},\"finish_reason\":\"stop\"}]}"))

(defn- capture-body
  "Runs a completion against a stubbed HTTP layer and returns the serialized
  request body that actually went out."
  [request]
  (let [bodies (atom [])]
    (with-redefs [http/post (fn [_url opts]
                              (swap! bodies conj (:body opts))
                              {:status 200 :headers {} :body stub-body})]
      (try
        (provider/complete :openai-compatible request)
        (catch Exception ex
          ;; Capturing the payload is the point; a response-parse failure says
          ;; nothing about the request contract under test.
          (swap! bodies conj (str "::error:" (.getMessage ex))))))
    (first @bodies)))

(defn- sent-max-tokens [body]
  (some-> (re-find #"\"max_tokens\":(\d+)" body) second parse-long))

(defn- request [config extra]
  (merge {:model "infered/auto"
          :messages [{:role :user :content "say pong"}]
          :tools []
          :provider/config config}
         extra))

(deftest request-carries-explicit-max-tokens
  (testing "no :max-tokens in config still yields an explicit cap on the wire"
    (let [body (capture-body (request base-config {}))
          sent (sent-max-tokens body)]
      (is (some? body) "provider must have issued a request")
      (is (some? sent) "payload must include max_tokens")
      (is (pos? sent)))))

(deftest configured-max-tokens-is-honoured-but-bounded
  (testing "a generous configured cap is sent, clamped to the model window"
    (let [body (capture-body (request (assoc base-config :max-tokens 65536) {}))
          sent (sent-max-tokens body)]
      (is (some? sent))
      (is (<= sent 65536) "must never exceed the configured cap")
      (is (> sent 4096) "must not collapse to a token-starved value"))))

(deftest streaming-request-carries-max-tokens
  (testing "the streaming payload carries the same cap as the blocking one"
    (let [body (capture-body (request base-config {:on-delta (fn [_])}))]
      (is (some? body))
      (is (some? (sent-max-tokens body)) "streaming payload must include max_tokens"))))
