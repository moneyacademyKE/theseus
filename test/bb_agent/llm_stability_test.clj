(ns bb-agent.llm-stability-test
  (:require [bb-agent.circuit-breaker :as cb]
            [bb-agent.compression :as compression]
            [bb-agent.core :as core]
            [bb-agent.error-classifier :as ec]
            [bb-agent.fallback :as fallback]
            [bb-agent.provider :as provider]
            [bb-agent.retry :as retry]
            [bb-agent.tool :as tool]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io ByteArrayInputStream InputStream)))

(deftest error-classifier-covers-real-llm-failures
  (testing "JVM/HTTP2/Anthropic-529/SSE transport errors classify as retryable :infra"
    (doseq [msg ["Provider request failed with status 529 — overloaded"
                 "java.io.IOException: Connection reset"
                 "javax.net.ssl.SSLHandshakeException: Remote host terminated the handshake"
                 "stream interrupted"
                 "HTTP/2 GOAWAY received"
                 "Premature EOF while reading body"]]
      (let [c (ec/classify msg)]
        (is (= :infra (:kind c)) (str "expected :infra for: " msg))
        (is (true? (ec/retryable? c)) (str "expected retryable for: " msg)))))
  (testing "context-overflow? detects token/context ceiling 400s"
    (is (true? (ec/context-overflow? "This model's maximum context length is 128000 tokens")))
    (is (true? (ec/context-overflow? "Error: context_length_exceeded")))
    (is (true? (ec/context-overflow? "prompt is too long: 210000 tokens")))
    (is (false? (ec/context-overflow? "invalid model id")))))

(deftest retry-honors-retry-after-and-sane-defaults
  (testing "production defaults use sane LLM backoff instead of sub-second burn"
    (let [d (retry/defaults)]
      (is (>= (:base-ms d) 500))
      (is (>= (:max-ms d) 10000))))
  (testing "with-retries honors :retry-after-ms from ex-data (clamped to 30s)"
    (let [slept (atom [])
          calls (atom 0)
          res (retry/with-retries
                {:max-attempts 3
                 :base-ms 50
                 :max-ms 500
                 :jitter 0.0
                 :sleep #(swap! slept conj %)}
                (fn []
                  (let [n (swap! calls inc)]
                    (case n
                      1 (throw (ex-info "429 Too Many Requests" {:status 429 :retry-after-ms 3000}))
                      2 (throw (ex-info "429 Too Many Requests" {:status 429 :retry-after-ms 90000}))
                      :ok))))]
      (is (= :success (:outcome res)))
      (is (= [3000 30000] @slept))))
  (testing "parse-retry-after-ms handles retry-after-ms, seconds, and RFC 1123 HTTP-date"
    (is (= 1500 (#'provider/parse-retry-after-ms {"retry-after-ms" "1500"})))
    (is (= 4000 (#'provider/parse-retry-after-ms {"Retry-After" "4"})))
    (let [future-date (.format java.time.format.DateTimeFormatter/RFC_1123_DATE_TIME
                               (.plusSeconds (java.time.ZonedDateTime/now java.time.ZoneOffset/UTC) 12))
          ms (#'provider/parse-retry-after-ms {"retry-after" future-date})]
      (is (and (number? ms) (<= 5000 ms 15000))))))

(deftest sse-stream-hardening
  (testing "in-stream SSE {\"error\": ...} throws ex-info with upstream code (retryable)"
    (let [payload "data: {\"error\":{\"message\":\"upstream gateway timeout\",\"code\":504}}\n\n"
          stream (ByteArrayInputStream. (.getBytes payload "UTF-8"))]
      (try
        (#'provider/read-openai-sse-stream! stream 200 (fn [_] nil) 5000)
        (is false "expected exception on SSE error frame")
        (catch clojure.lang.ExceptionInfo e
          (is (= 504 (:status (ex-data e))))
          (is (= :infra (:kind (ec/classify (ex-message e)))))))))
  (testing "reasoning-only SSE stream returns :reasoning without crashing"
    (let [payload (str "data: {\"choices\":[{\"delta\":{\"reasoning_content\":\"thinking...\"},\"finish_reason\":null}]}\n\n"
                       "data: {\"choices\":[{\"delta\":{},\"finish_reason\":\"stop\"}]}\n\n"
                       "data: [DONE]\n\n")
          stream (ByteArrayInputStream. (.getBytes payload "UTF-8"))
          res (#'provider/read-openai-sse-stream! stream 200 (fn [_] nil) 5000)]
      (is (= "thinking..." (:reasoning res)))))
  (testing "stalled SSE InputStream is aborted by per-chunk idle timeout"
    (let [closed (atom false)
          stalled-stream (proxy [InputStream] []
                           (read
                             ([] (while (not @closed) (Thread/sleep 15))
                                 (throw (java.io.IOException. "Stream closed")))
                             ([^bytes _b _off _len]
                              (while (not @closed) (Thread/sleep 15))
                              (throw (java.io.IOException. "Stream closed"))))
                           (close [] (reset! closed true)))
          t0 (System/currentTimeMillis)]
      (is (thrown-with-msg?
           clojure.lang.ExceptionInfo
           #"idle|closed|interrupted"
           (#'provider/read-openai-sse-stream! stalled-stream 200 (fn [_] nil) 120)))
      (is (< (- (System/currentTimeMillis) t0) 2000)
          "idle watchdog must abort stalled stream promptly"))))

(deftest breaker-isolated-per-provider-model
  (testing "tripping [:infered-router auto] does not block [:infered-router auto-budget]"
    (let [br-atom @#'core/provider-breaker
          saved @br-atom]
      (try
        (reset! br-atom (-> (cb/breaker 2 60)
                            (cb/record-failure [:infered-router "infered/auto"] 1000)
                            (cb/record-failure [:infered-router "infered/auto"] 1000)))
        (with-redefs [provider/complete (fn [_p req] {:role :assistant :content (str "ok:" (:model req))})]
          (let [res (#'core/complete-retrying
                     {:retry {:max-attempts 1}}
                     :infered-router
                     {:model "infered/auto-budget" :messages []})]
            (is (= "ok:infered/auto-budget" (:content res)))))
        (finally
          (reset! br-atom saved))))))

(deftest fallback-emits-switch-event
  (testing "try-chain invokes :on-switch callback when failing over to next step"
    (let [switches (atom [])
          res (fallback/try-chain
               [{:provider :p1 :model "m1"} {:provider :p2 :model "m2"}]
               (fn [step]
                 (if (= :p1 (:provider step))
                   (throw (ex-info "503 upstream overloaded" {:status 503}))
                   {:role :assistant :content "rescued"}))
               []
               {:on-switch #(swap! switches conj %)})]
      (is (= "rescued" (:content res)))
      (is (= 1 (count @switches)))
      (is (= [:p1 "m1"] (:from (first @switches))))
      (is (= [:p2 "m2"] (:to (first @switches))))
      (is (= :infra (:kind (first @switches)))))))

(deftest pruned-tool-rounds-preserve-wire-ids-and-trim-fat-args
  (let [fat (apply str (repeat 5000 "x"))
        msgs [{:role :user :content "build app"}
              {:role :assistant :tool/requests [{:tool/name "write_file" :tool/args {:path "a.clj" :content fat}}
                                                {:tool/name "read_file" :tool/args {:path "b.clj"}}]}
              {:role :tool :tool/results [{:tool/name "write_file" :status :ok :output "wrote"}
                                          {:tool/name "read_file" :status :ok :output fat}]}
              {:role :assistant :tool/requests [{:tool/name "read_file" :tool/args {:path "c.clj"}}]}
              {:role :tool :tool/results [{:tool/name "read_file" :status :ok :output "fresh"}]}]
        pruned (compression/prune-old-tool-results msgs 1)]
    (testing "OpenAI wire format preserves every tool_call_id after pruning (no 400!)"
      (let [wire (provider/openai-wire-messages pruned)
            call-ids (->> wire (mapcat #(get % "tool_calls")) (map #(get % "id")))
            tool-ids (->> wire (filter #(= "tool" (get % "role"))) (map #(get % "tool_call_id")))]
        (is (= ["call-0" "call-1" "call-2"] call-ids))
        (is (= call-ids tool-ids) "every tool_call_id must have a matching role=tool message")))
    (testing "Anthropic wire format preserves every tool_use_id after pruning (no 400!)"
      (let [payload (provider/anthropic-wire-payload pruned)
            amsgs (:messages payload)
            use-ids (->> amsgs (filter #(= "assistant" (:role %)))
                         (mapcat :content) (filter #(= "tool_use" (:type %))) (map :id))
            res-ids (->> amsgs (filter #(= "user" (:role %)))
                         (mapcat #(if (vector? (:content %)) (:content %) []))
                         (filter #(= "tool_result" (:type %))) (map :tool_use_id))]
        (is (= use-ids res-ids) "every tool_use_id must have a matching tool_result block")
        (is (not-any? #(= "tool" (:role %)) amsgs) "Anthropic payload must never contain role=tool")))
    (testing "old oversized tool_request args (e.g. write_file content) are compacted"
      (let [old-content (get-in pruned [1 :tool/requests 0 :tool/args :content])]
        ;; Bounded to the pruned-arg cap, not gutted to a bare stub: the model
        ;; must still be able to read what it wrote on a long-horizon task.
        (is (< (count (str old-content)) 1000))
        (is (> (count (str old-content)) 150))
        (is (str/includes? (str old-content) "pruned"))))))

(deftest chaos-stress-fixes-test
  (testing "truncated SSE stream mid-tool_calls throws retryable :infra instead of executing half-baked tool call"
    (let [payload "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":0,\"id\":\"c1\",\"function\":{\"name\":\"write_file\",\"arguments\":\"{\\\"path\\\":\\\"/tmp/x\\\"\"}}]},\"finish_reason\":null}]}\n\n"
          stream (ByteArrayInputStream. (.getBytes payload "UTF-8"))]
      (try
        (#'provider/read-openai-sse-stream! stream 200 (fn [_] nil) 5000)
        (is false "must throw on cut-off tool_calls stream")
        (catch clojure.lang.ExceptionInfo e
          (is (= :infra (:kind (ec/classify (ex-message e)))))))))
  (testing "empty-200 content errors classify as retryable :infra"
    (doseq [msg ["Provider stream did not include assistant content"
                 "Provider response did not include assistant content"
                 "Provider response did not include content"
                 "Provider stream cut off during tool_calls"]]
      (is (= :infra (:kind (ec/classify msg))) msg)
      (is (true? (ec/retryable? (ec/classify msg))) msg)))
  (testing "emergency-trim-history drops oldest non-system turns while keeping system & newest messages"
    (let [msgs [{:role :system :content "sys"}
                {:role :user :content "old-1"}
                {:role :assistant :content "ans-1"}
                {:role :user :content "old-2"}
                {:role :assistant :content "ans-2"}
                {:role :user :content "latest"}]
          trimmed (compression/emergency-trim-history msgs)]
      (is (< (count trimmed) (count msgs)))
      (is (= "sys" (:content (first trimmed))))
      (is (= "latest" (:content (last trimmed))))))
  (testing "malformed JSON tool args flag :tool/args-malformed? and refuse execution"
    (let [req (#'provider/openai-tool-request {:id "c1" :function {:name "read_file" :arguments "{bad json"}})
          res (tool/handle-tool-request req {})]
      (is (true? (:tool/args-malformed? req)))
      (is (= :error (:status res)))
      (is (false? (:executed? res))))))

(deftest ratelimit-reset-headers-and-cooldown-aware-fallback-routing-test
  (testing "parse-retry-after-ms handles x-ratelimit-reset* Go duration strings and Retry-After"
    (is (= 90000 (provider/parse-retry-after-ms {"x-ratelimit-reset-requests" "1m30s"})))
    (is (= 250 (provider/parse-retry-after-ms {"X-RateLimit-Reset-Tokens" "250ms"})))
    (is (= 12000 (provider/parse-retry-after-ms {"Retry-After" "12"}))))
  (testing "fallback/try-chain records 429 cooldown, skips cooling primary, and restores after reset"
    (fallback/clear-cooldowns!)
    (try
      (let [chain [{:provider :p1 :model "m1"} {:provider :p2 :model "m2"}]
            calls (atom [])
            t0 1000000]
        (let [r1 (fallback/try-chain chain
                                     (fn [s]
                                       (swap! calls conj (:provider s))
                                       (if (= :p1 (:provider s))
                                         (throw (ex-info "Rate limited" {:status 429 :retry-after-ms 30000}))
                                         {:text "from-p2"}))
                                     [] {:now-ms t0})]
          (is (= :p2 (:fallback/served-by r1)))
          (is (= [:p1 :p2] @calls)))
        (reset! calls [])
        (let [r2 (fallback/try-chain chain
                                     (fn [s] (swap! calls conj (:provider s)) {:text (name (:provider s))})
                                     [] {:now-ms (+ t0 5000)})]
          (is (= [:p2] @calls))
          (is (= "p2" (:text r2))))
        (reset! calls [])
        (let [r3 (fallback/try-chain chain
                                     (fn [s] (swap! calls conj (:provider s)) {:text (name (:provider s))})
                                     [] {:now-ms (+ t0 31000)})]
          (is (= [:p1] @calls))
          (is (= "p1" (:text r3)))))
      (finally
        (fallback/clear-cooldowns!)))))
