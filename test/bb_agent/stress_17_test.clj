(ns bb-agent.stress-17-test
  (:require [babashka.http-client :as http]
            [bb-agent.compression :as comp]
            [bb-agent.error-classifier :as ec]
            [bb-agent.provider :as p]
            [bb-agent.tool :as tool]
            [bb-agent.web-turn :as wt]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (java.io ByteArrayInputStream)))

(deftest fix-1-sse-string-tool-call-index
  (testing "SSE tool_calls with string index \"0\" parses cleanly without ClassCastException"
    (let [payload "data: {\"choices\":[{\"delta\":{\"tool_calls\":[{\"index\":\"0\",\"id\":\"c1\",\"function\":{\"name\":\"read_file\",\"arguments\":\"{\\\"path\\\":\\\"a\\\"}\"}}]},\"finish_reason\":\"tool_calls\"}]}\n\ndata: [DONE]\n\n"
          res (#'p/read-openai-sse-stream! (ByteArrayInputStream. (.getBytes payload "UTF-8")) 200 (fn [_] nil) 2000)]
      (is (= 1 (count (:tool/requests res))))
      (is (= "read_file" (:tool/name (first (:tool/requests res))))))))

(deftest fix-2-and-3-http-200-json-error-bodies
  (testing "non-streaming 200 OK with {:error {:code 503}} throws typed upstream error"
    (with-redefs [http/post (fn [_ _] {:status 200 :body (json/generate-string {:error {:code 503 :message "overloaded"}})})]
      (try
        (p/complete :openai-compatible {:model "m" :messages [{:role :user :content "hi"}]
                                        :provider/config {:base-url "http://x" :api-key "k"}})
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (is (= 503 (:status (ex-data e))))
          (is (str/includes? (ex-message e) "overloaded"))))))
  (testing "streaming request receiving 200 JSON error body throws typed upstream error"
    (with-redefs [http/post (fn [_ _] {:status 200 :headers {"content-type" "application/json"}
                                       :body (ByteArrayInputStream. (.getBytes "{\"error\":{\"code\":503,\"message\":\"upstream busy\"}}" "UTF-8"))})]
      (try
        (p/complete :openai-compatible {:model "m" :messages [{:role :user :content "hi"}]
                                        :stream/on-delta (fn [_] nil)
                                        :provider/config {:base-url "http://x" :api-key "k"}})
        (is false "expected throw")
        (catch clojure.lang.ExceptionInfo e
          (is (= 503 (:status (ex-data e))))
          (is (str/includes? (ex-message e) "upstream busy")))))))

(deftest fix-4-non-map-json-tool-args-refused
  (testing "JSON array/scalar tool arguments flag :tool/args-malformed? and refuse execution"
    (let [req (#'p/openai-tool-request {:id "c1" :function {:name "shell" :arguments "[1,2]"}})
          res (tool/handle-tool-request req {:cwd "/tmp" :approval/ask (constantly :approved)})]
      (is (true? (:tool/args-malformed? req)))
      (is (= :error (:status res)))
      (is (false? (:executed? res))))))

(deftest fix-5-6-7-openai-wire-pairing-and-nil-content
  (testing "fewer tool/results than tool/requests pads missing tool_call_ids"
    (let [wire (p/openai-wire-messages
                [{:role :assistant :tool/requests [{:tool/name "a" :tool/args {}} {:tool/name "b" :tool/args {}}]}
                 {:role :tool :tool/results [{:status :ok}]}])
          call-ids (map #(get % "id") (get-in wire [0 "tool_calls"]))
          tool-ids (map #(get % "tool_call_id") (filter #(= "tool" (get % "role")) wire))]
      (is (= call-ids tool-ids))))
  (testing "dangling tool_calls before user message gets synthetic tool responses"
    (let [wire (p/openai-wire-messages
                [{:role :assistant :tool/requests [{:tool/name "a" :tool/args {}}]}
                 {:role :user :content "interrupted"}])
          call-ids (map #(get % "id") (get-in wire [0 "tool_calls"]))
          tool-ids (map #(get % "tool_call_id") (filter #(= "tool" (get % "role")) wire))]
      (is (= call-ids tool-ids))))
  (testing "nil content on non-tool assistant message is coerced to empty string"
    (let [wire (p/openai-wire-messages [{:role :assistant :content nil}])]
      (is (string? (get-in wire [0 "content"]))))))

(deftest fix-8-9-10-11-anthropic-wire-hygiene
  (testing "consecutive user messages merge into one user message"
    (let [msgs (:messages (p/anthropic-wire-payload [{:role :user :content "hi"} {:role :user :content "checkpoint"}]))]
      (is (= 1 (count msgs)))
      (is (= "user" (:role (first msgs))))
      (is (str/includes? (str (:content (first msgs))) "hi"))
      (is (str/includes? (str (:content (first msgs))) "checkpoint"))))
  (testing "nil/empty text messages are omitted or guarded cleanly"
    (let [msgs (:messages (p/anthropic-wire-payload [{:role :user :content "hi"} {:role :assistant :content nil} {:role :user :content ""}]))]
      (is (every? #(not (str/blank? (str (:content %)))) msgs))))
  (testing "fewer tool/results and dangling tool_use always emit matching tool_result blocks"
    (let [m1 (:messages (p/anthropic-wire-payload
                         [{:role :assistant :tool/requests [{:tool/name "a" :tool/args {}} {:tool/name "b" :tool/args {}}]}
                          {:role :tool :tool/results [{:status :ok}]}]))
          use-ids (map :id (filter #(= "tool_use" (:type %)) (:content (first m1))))
          res-ids (map :tool_use_id (filter #(= "tool_result" (:type %)) (:content (second m1))))]
      (is (= use-ids res-ids)))
    (let [m2 (:messages (p/anthropic-wire-payload
                         [{:role :assistant :tool/requests [{:tool/name "a" :tool/args {}}]}
                          {:role :user :content "interrupted"}]))
          use-ids (map :id (filter #(= "tool_use" (:type %)) (:content (first m2))))
          res-ids (->> (rest m2)
                       (mapcat #(if (vector? (:content %)) (:content %) []))
                       (filter #(= "tool_result" (:type %)))
                       (map :tool_use_id))]
      (is (= use-ids res-ids)))))

(deftest fix-12-openai-usage-reasoning-tokens
  (testing "openai-usage extracts :tokens/reasoning from completion_tokens_details"
    (let [u (#'p/openai-usage {:usage {:prompt_tokens 100 :completion_tokens 200
                                       :completion_tokens_details {:reasoning_tokens 180}}})]
      (is (= 180 (:tokens/reasoning u))))))

(deftest fix-13-error-classifier-transport-codes
  (testing "408, 499, 525, 526, ECONNRESET, Socket closed, Unexpected end of file classify as :infra"
    (doseq [s ["status 408" "status 499" "status 525" "status 526"
               "ECONNRESET" "Socket closed" "Unexpected end of file from server"]]
      (is (= :infra (:kind (ec/classify s))) s)
      (is (true? (ec/retryable? (ec/classify s))) s))))

(deftest fix-14-and-15-web-turn-cancel-and-prune-protection
  (testing "prune-jobs! never evicts :running or :queued jobs even when oldest"
    (let [saved @wt/jobs]
      (try
        (reset! wt/jobs
                (into {"job-old-running" {:job/id "job-old-running" :status :running :submitted-at 1}}
                      (for [i (range 2 75)]
                        [(str "job-" i) {:job/id (str "job-" i) :status :done :submitted-at i}])))
        (#'wt/prune-jobs!)
        (is (contains? @wt/jobs "job-old-running") "active running job must survive pruning")
        (finally
          (reset! wt/jobs saved)))))
  (testing "web_turn passes :turn/cancelled? predicate to core/run-turn!"
    (let [src (slurp "src/bb_agent/web_turn.clj")]
      (is (or (str/includes? src ":turn/cancelled?")
              (str/includes? src ":turn/cancel?"))))))

(deftest fix-16-emergency-trim-single-giant-message
  (testing "emergency-trim-history truncates an oversized single user message when no old turns exist"
    (let [big (apply str (repeat 25000 "a"))
          msgs [{:role :system :content "sys"} {:role :user :content big}]
          out (comp/emergency-trim-history msgs)]
      (is (not= out msgs))
      (is (< (count (:content (second out))) (count big))))))

(deftest fix-17-fallback-model-cost-attribution
  (testing "core/finish-turn passes effective serving model (:fallback/model or primary) to usage/event"
    (let [src (slurp "src/bb_agent/core.clj")
          idx (.indexOf src "(usage/append-event!")]
      (is (str/includes? (subs src idx (min (count src) (+ idx 350)))
                         "(or (:fallback/model turn) (:model cfg))")))))
