(ns bb-agent.telegram-miniapp-route-test
  "The /api/miniapp-auth HTTP seam, exercised through web/app.

   The point of this suite is the SECURITY BOUNDARY, not the happy path: the
   Mini App door must mint sessions only for allowlisted Telegram users, must
   refuse a tampered payload, and must never accept a forged role. A test that
   only proved 'valid initData returns a token' would pass on a build that
   also handed tokens to strangers.

   Signing comes from the independent oracle (bb-agent.test-miniapp-signing),
   so a broken production signing path cannot make these assertions agree with
   it."
  (:require [bb-agent.config :as config]
            [bb-agent.test-miniapp-signing :as signing]
            [bb-agent.web :as web]
            [cheshire.core :as json]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private bot-token "123456:MINIAPP-ROUTE-TEST")
(def ^:private owner-id 1608111860)

(defn- signed-init-data [user-id]
  (signing/init-data bot-token
                     {"query_id" "AAE"
                      "user" (signing/user-json user-id)}
                     {:auth-date (quot (System/currentTimeMillis) 1000)}))

(defn- post-auth [body]
  (web/app {:request-method :post
            :uri "/api/miniapp-auth"
            :headers {"content-type" "application/json"}
            :body (java.io.ByteArrayInputStream. (.getBytes ^String body "UTF-8"))}))

(deftest miniapp-auth-mints-only-for-the-allowlist
  (with-redefs [config/load-config
                (constantly {:telegram {:token bot-token
                                        :allowed-user-ids [owner-id]}})]
    (testing "allowlisted Telegram user gets a real deck session"
      (let [res (post-auth (json/generate-string {:initData (signed-init-data owner-id)}))
            body (json/parse-string (:body res) true)]
        (is (= 200 (:status res)))
        (is (string? (:token body)))
        (is (= "owner" (:role body)))))
    (testing "stranger with a valid Telegram signature is refused"
      (let [res (post-auth (json/generate-string {:initData (signed-init-data 999)}))]
        (is (= 401 (:status res)))
        (is (= "not-allowed" (:error (json/parse-string (:body res) true))))))
    (testing "tampered initData is refused"
      (let [bad (str/replace (signed-init-data owner-id) "query_id=AAE" "query_id=BBB")
            res (post-auth (json/generate-string {:initData bad}))]
        (is (= 401 (:status res)))
        (is (= "bad-init-data" (:error (json/parse-string (:body res) true))))))
    (testing "missing initData is refused, not defaulted"
      (is (= 401 (:status (post-auth (json/generate-string {:initData nil}))))))
    (testing "no configured bot token refuses everything (fail closed)"
      (with-redefs [config/load-config (constantly {:telegram {}})]
        (is (= 401 (:status (post-auth (json/generate-string
                                        {:initData (signed-init-data owner-id)})))))))))
