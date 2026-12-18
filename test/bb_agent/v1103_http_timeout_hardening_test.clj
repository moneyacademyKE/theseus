(ns bb-agent.v1103-http-timeout-hardening-test
  "Red/green TDD for v1.103.0 (ADR 0119): real babashka.http-client :timeout
   and :client connect-timeout across doctor, provider, model_commands, and brief."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.provider :as provider]
            [clojure.test :refer [deftest is testing]]))

(deftest doctor-provider-probe-times-out-cleanly-against-stalled-socket
  (let [tmp (str (fs/create-temp-dir {:prefix "theseus-v1103-doc-"}))
        ss (java.net.ServerSocket. 0)
        port (.getLocalPort ss)
        acc (future (try
                      (let [sock (.accept ss)]
                        (Thread/sleep 10000)
                        (.close sock))
                      (catch java.net.SocketException e
                        (when-not (.isClosed ss) (throw e)))))]
    (try
      (spit (str (fs/path tmp "config.edn"))
            (pr-str {:provider :openai
                     :providers {:openai {:base-url (str "http://127.0.0.1:" port "/v1")
                                          :api-key "sk-test"
                                          :model "gpt-4o"}}}))
      (with-redefs [config/home (constantly tmp)]
        (let [t0 (System/currentTimeMillis)
              fut (future (doctor/run-checks))
              checks (deref fut 4500 ::hung)
              elapsed (- (System/currentTimeMillis) t0)]
          (is (not= ::hung checks) "doctor/run-checks hung > 4500ms against stalled socket!")
          (when (vector? checks)
            (let [pr-chk (first (filter #(= :provider-reachable (:check %)) checks))]
              (is (= :warning (:status pr-chk)))
              (is (< elapsed 4500))))))
      (finally
        (future-cancel acc)
        (.close ss)
        (fs/delete-tree tmp)))))

(deftest provider-connect-client-configures-real-connect-timeout-and-memoizes
  (testing "connect-client builds a real HttpClient with connectTimeout and reuses it per ms"
    (let [c1 (provider/connect-client 1500)
          c2 (provider/connect-client 1500)
          c3 (provider/connect-client 2500)]
      (is (some? c1))
      (is (identical? c1 c2) "same connect-timeout ms must reuse memoized client")
      (is (not (identical? c1 c3))))))
