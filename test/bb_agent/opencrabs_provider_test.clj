(ns bb-agent.opencrabs-provider-test
  "The built-in OpenCrabs inference service as a Theseus provider.

  Three contracts, each one learned the hard way against the live endpoint:

  1. Dispatch — `:opencrabs` must route through the OpenAI-compatible code
     path, or every call dies on `complete :default` (\"Unsupported provider\").
  2. Auth — the install identity is mandatory. Without it the service answers
     401; with a blank key the request must fail closed with a structured
     :config/key error, not a nil header.
  3. Identity — the service 403s \"client not accepted\" for any User-Agent
     that is not `opencrabs/<version>`, so a provider must be able to declare
     its own :user-agent and have it ride both the blocking and streaming
     requests."
  (:require [babashka.http-client :as http]
            [bb-agent.doctor :as doctor]
            [bb-agent.provider :as provider]
            [clojure.test :refer [deftest is testing]]))

(def ^:private stub-body
  (str "{\"choices\":[{\"message\":{\"role\":\"assistant\",\"content\":\"pong\"},"
       "\"finish_reason\":\"stop\"}]}"))

(def ^:private base-config
  {:base-url "https://inference.example.test/v1"
   :api-key "install-identity"
   :timeout-ms 1000})

(defn- stub-response
  "A 200 mirroring babashka.http-client's body shape: a String by default,
  an InputStream when the caller asked for `:as :stream`. The provider relies
  on BOTH — it parses the blocking body as text and slurps the streamed one —
  so a stub that always returns one shape tests a fiction."
  [opts]
  {:status 200
   :headers {}
   :body (if (= :stream (:as opts))
           (java.io.ByteArrayInputStream. (.getBytes stub-body "UTF-8"))
           stub-body)})

(defn- capture-requests
  "Runs `f` against a stubbed HTTP layer and returns the captured requests
  as `{:url ... :headers ...}` maps."
  [f]
  (let [seen (atom [])]
    (with-redefs [http/post (fn [url opts]
                              (swap! seen conj {:url url :headers (:headers opts)})
                              (stub-response opts))]
      (f))
    @seen))

(defn- complete [config extra]
  (provider/complete :opencrabs
                     (merge {:model "deepseek-v4.1-flash"
                             :messages [{:role :user :content "say pong"}]
                             :tools []
                             :provider/config config}
                            extra)))

(deftest dispatches-through-the-openai-compatible-path
  (testing ":opencrabs reaches /chat/completions and returns assistant content"
    (let [seen (atom nil)
          msg (with-redefs [http/post (fn [url opts]
                                        (reset! seen {:url url :headers (:headers opts)})
                                        (stub-response opts))]
                (complete base-config {}))]
      (is (= "pong" (:content msg)))
      (is (= :assistant (:role msg)))
      (is (= "https://inference.example.test/v1/chat/completions" (:url @seen))))))

(deftest install-identity-is-mandatory
  (testing "a provider entry without :api-key fails closed with a structured error"
    (let [thrown (try
                   (complete (dissoc base-config :api-key) {})
                   nil
                   (catch Exception e e))]
      (is (some? thrown) "blank api-key must not reach the network")
      (is (= :api-key (:config/key (ex-data thrown)))))))

(deftest declared-user-agent-rides-both-request-shapes
  (testing "blocking request carries the configured User-Agent"
    (let [seen (capture-requests #(complete (assoc base-config :user-agent "opencrabs/0.6.2") {}))]
      (is (= "opencrabs/0.6.2" (get-in (first seen) [:headers "user-agent"])))
      (is (= "Bearer install-identity" (get-in (first seen) [:headers "authorization"])))))

  (testing "streaming request carries the same User-Agent"
    (let [seen (capture-requests
                #(complete (assoc base-config :user-agent "opencrabs/0.6.2")
                           {:stream/on-delta (fn [_])}))]
      (is (= "opencrabs/0.6.2" (get-in (first seen) [:headers "user-agent"])))))

  (testing "no :user-agent configured means no invented identity header"
    (let [seen (capture-requests #(complete base-config {}))]
      (is (nil? (get-in (first seen) [:headers "user-agent"]))))))

(deftest doctor-treats-opencrabs-as-a-remote-keyed-provider
  (let [cfg (fn [provider-cfg]
              {:provider :opencrabs :providers {:opencrabs provider-cfg}})]
    (testing "complete entry is ok"
      (is (= :ok (:status (doctor/check-provider-config
                           (cfg {:base-url "https://inference.example.test/v1"
                                 :api-key "install-identity"}))))))
    (testing "missing key is an error, not a silent omission"
      (let [res (doctor/check-provider-config
                 (cfg {:base-url "https://inference.example.test/v1"}))]
        (is (= :error (:status res)))
        (is (= [:api-key] (:missing res)))))
    (testing "missing provider block is an error"
      (is (= :error (:status (doctor/check-provider-config
                              {:provider :opencrabs :providers {}})))))))

(deftest model-list-key-is-not-decoration
  (testing "a consumed top-level :models key passes the unknown-key guard"
    (is (= :ok (:status (#'doctor/check-unknown-config-keys
                         {:provider :opencrabs
                          :model "deepseek-v4.1-flash"
                          :models ["deepseek-v4.1-flash"]})))))
  (testing "the guard still rejects a key nothing reads"
    (is (= :error (:status (#'doctor/check-unknown-config-keys
                            {:provider :opencrabs :invented/key 1}))))))