(ns bb-agent.v157-mcp-truncation-and-browser-cli-breaker-test
  (:require [bb-agent.autonomy-wiring :as aw]
            [bb-agent.mcp-client :as mcp]
            [bb-agent.tool-breaker :as tb]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- json-resp [id result]
  {:status 200
   :headers {"content-type" "application/json" "mcp-session-id" "s-v157"}
   :body (json/generate-string {:jsonrpc "2.0" :id id :result result})})

(defn- make-client [extra-resps opts]
  (let [calls (atom [])
        queue (atom (concat [(json-resp 1 {:protocolVersion "2025-03-26"
                                           :serverInfo {:name "srv" :version "1"}
                                           :capabilities {:tools {}}})
                             {:status 202 :body "" :headers {}}]
                            extra-resps))
        tr (fn [url req]
             (swap! calls conj {:url url :request req})
             (let [r (first @queue)]
               (swap! queue rest)
               (or r {:status 500 :body "empty"})))]
    {:calls calls
     :client (mcp/connect (merge {:url "http://127.0.0.1:9210/mcp" :transport tr} opts))}))

(deftest mcp-call-tool-bounds-oversized-results-and-sends-progress-token-test
  (testing "Oversized MCP tool text blocks truncate transparently with notice; small results stay untouched"
    (let [big-text (apply str (repeat 2000 "Z"))
          {:keys [client calls]}
          (make-client [(json-resp 2 {:content [{:type "text" :text big-text}]})
                        (json-resp 3 {:content [{:type "text" :text "small-ok"}]})]
                       {:max-result-chars 300})
          r-big (mcp/call-tool client "dump" {:table "logs"} {:progress-token "pt-42"})
          r-small (mcp/call-tool client "ping" {})
          wire-big (json/parse-string (get-in (nth @calls 2) [:request :body]) true)
          wire-small (json/parse-string (get-in (nth @calls 3) [:request :body]) true)]
      (is (true? (:ok? r-big)))
      (is (true? (:truncated? r-big)))
      (let [txt (get-in r-big [:result :content 0 :text])]
        (is (< (count txt) (count big-text)))
        (is (str/includes? txt "[MCP result truncated:")))
      (is (= "pt-42" (get-in wire-big [:params :_meta :progressToken])))
      (is (true? (:ok? r-small)))
      (is (nil? (:truncated? r-small)))
      (is (= "small-ok" (get-in r-small [:result :content 0 :text])))
      (is (nil? (get-in wire-small [:params :_meta]))))))

(deftest tool-breaker-guards-browser-cli-in-pre-tool-gate-test
  (testing "browser_cli is guarded by tool-breaker and trips pre-tool-gate after 3 consecutive failures"
    (try
      (tb/reset!)
      (is (true? (tb/guarded-tool? "browser_cli")))
      (let [t0 1000000]
        (dotimes [_ 3]
          (tb/record-outcome! "browser_cli" false {:now-ms t0}))
        (let [gate (aw/pre-tool-gate
                    {:tool/name "browser_cli" :tool/args {:url "https://example.com"}}
                    {:hooks/enabled? false :tool-breaker/now-ms (+ t0 1000)})]
          (is (true? (:blocked? gate)))
          (is (= :tool-breaker (:source gate)))))
      (finally
        (tb/reset!)))))
