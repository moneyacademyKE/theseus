(ns bb-agent.telegram-miniapp-test
  "Red/green TDD suite for the Telegram Mini App port.

   The signing helper here is an INDEPENDENT ORACLE: it re-implements
   Telegram's documented HMAC derivation with JDK primitives instead of
   calling the namespace under test. If `derive-secret` had the key and
   message swapped (a very easy mistake), a test that signed with it would
   still pass and prove nothing."
  (:require [bb-agent.telegram-miniapp :as miniapp]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]])
  (:import (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def ^:private bot-token "123456:TEST-TOKEN-not-real")

(defn- oracle-hmac-str
  "HMAC-SHA256 with a String key (UTF-8)."
  ^bytes [^String key ^String msg]
  (let [mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. (.getBytes key "UTF-8") "HmacSHA256")))]
    (.doFinal mac (.getBytes msg "UTF-8"))))

(defn- oracle-hmac-bytes
  "HMAC-SHA256 with a raw byte[] key. Separate name on purpose: Clojure cannot
   overload two 2-arity fns on argument type, so a `^bytes`/`^String` pair
   silently collapses to whichever arity was declared last — and then the
   derived key round-trips through a String, corrupting every byte above 0x7F."
  ^bytes [^bytes key-bytes ^String msg]
  (let [mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. key-bytes "HmacSHA256")))]
    (.doFinal mac (.getBytes msg "UTF-8"))))

(defn- oracle-hex [^bytes bs]
  (apply str (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn- oracle-sign
  "Sign a data-check-string the way Telegram documents it: the literal
   \"WebAppData\" is the KEY, the bot token is the MESSAGE. Both HMACs run on
   raw bytes, so the derived key is never re-encoded."
  [token data-check-string]
  (oracle-hex (oracle-hmac-bytes (oracle-hmac-str "WebAppData" token)
                                 data-check-string)))

(defn- enc [s] (java.net.URLEncoder/encode ^String s "UTF-8"))

(defn- init-data
  "Build a validly signed initData string for `user-id`."
  ([user-id] (init-data user-id 1700000000))
  ([user-id auth-date]
   (let [user (str "{\"id\":" user-id ",\"first_name\":\"Moe\"}")
         fields {"auth_date" (str auth-date)
                 "query_id" "AAE"
                 "user" user}
         dcs (str/join "\n" (map (fn [[k v]] (str k "=" v)) (sort-by key fields)))
         hash (oracle-sign bot-token dcs)]
     (str "auth_date=" auth-date
          "&query_id=AAE"
          "&user=" (enc user)
          "&hash=" hash))))

(def ^:private now-ms (* 1700000000 1000))

(deftest data-check-string-excludes-hash-and-sorts
  (is (= "a=1\nb=2"
         (miniapp/data-check-string {"b" "2" "hash" "deadbeef" "a" "1"}))))

(deftest valid-init-data-verifies
  (let [v (miniapp/validate-init-data! bot-token (init-data 1608111860) {:now now-ms})]
    (is (some? v))
    (is (= 1608111860 (get-in v [:user :id])))
    (is (= "Moe" (get-in v [:user :first-name])))
    (is (= 1700000000 (:auth-date v)))))

(deftest tampering-fails
  (let [good (init-data 1608111860)
        tampered (str/replace good "Moe" "Eve")]
    (testing "payload changed under a valid hash"
      (is (nil? (miniapp/validate-init-data! bot-token tampered {:now now-ms}))))
    (testing "hash byte flipped"
      (is (nil? (miniapp/validate-init-data!
                 bot-token
                 (str (subs good 0 (dec (count good)))
                      (if (= \0 (last good)) "1" "0"))
                 {:now now-ms}))))
    (testing "wrong bot token"
      (is (nil? (miniapp/validate-init-data! "9:OTHER" good {:now now-ms}))))
    (testing "missing hash"
      (is (nil? (miniapp/validate-init-data!
                 bot-token (str/replace good #"&hash=[0-9a-f]+" "") {:now now-ms}))))))

(deftest stale-and-future-auth-dates-fail
  (let [old (init-data 1608111860 1600000000)
        future (init-data 1608111860 1800000000)]
    (testing "older than the max age"
      (is (nil? (miniapp/validate-init-data! bot-token old {:now now-ms}))))
    (testing "auth_date far in the future"
      (is (nil? (miniapp/validate-init-data! bot-token future {:now now-ms}))))))

(deftest parse-init-data-refuses-ambiguity
  (is (nil? (miniapp/parse-init-data nil)))
  (is (nil? (miniapp/parse-init-data "")))
  (is (nil? (miniapp/parse-init-data "nokeyvaluepair")))
  (is (nil? (miniapp/parse-init-data "a=1&a=2")) "duplicate key is ambiguous, refuse")
  (is (= {"a" "1"} (miniapp/parse-init-data "a=1"))))

(deftest role-mapping-fails-closed
  (testing "allowlisted member becomes owner"
    (is (= :owner (miniapp/role-for 1608111860 {:allowed-user-ids [1608111860 293040805]}))))
  (testing "stranger gets nothing"
    (is (nil? (miniapp/role-for 999 {:allowed-user-ids [1608111860]}))))
  (testing "missing allowlist denies everyone"
    (is (nil? (miniapp/role-for 1608111860 {}))))
  (testing "nil user denies"
    (is (nil? (miniapp/role-for nil {:allowed-user-ids [1608111860]})))))

(deftest deck-url-and-button
  (is (nil? (miniapp/deck-url {})) "no public url -> no url, never invented")
  (is (nil? (miniapp/deck-url {:public-url "  "})))
  (is (= "https://deck.example/?miniapp=1"
         (miniapp/deck-url {:public-url "https://deck.example/"})))
  (is (nil? (miniapp/deck-button {})) "no url -> no button")
  (let [kb (miniapp/deck-button {:public-url "https://deck.example"})]
    (is (= "https://deck.example/?miniapp=1"
           (get-in kb [:inline_keyboard 0 0 :web_app :url])))))

(deftest authenticate-maps-failures
  (testing "no bot token configured"
    (is (= {:error :no-config} (miniapp/authenticate! {:telegram {}} "x"))))
  (testing "no allowlist configured denies rather than allowing"
    (is (= {:error :no-config}
           (miniapp/authenticate! {:telegram {:token bot-token}} (init-data 1608111860)))))
  (testing "bad init data"
    (is (= {:error :bad-init-data}
           (miniapp/authenticate! {:telegram {:token bot-token
                                              :allowed-user-ids [1608111860]}}
                                  "garbage"))))
  (testing "valid init data for a non-allowlisted user"
    (let [r (miniapp/authenticate! {:telegram {:token bot-token
                                               :allowed-user-ids [1 2]}}
                                   (init-data 1608111860)
                                   {:now now-ms})]
      (is (= :not-allowed (:error r)))
      (is (= 1608111860 (:user-id r)))))
  (testing "valid init data for an allowlisted user mints a real deck session"
    (let [r (miniapp/authenticate! {:telegram {:token bot-token
                                               :allowed-user-ids [1608111860]}}
                                   (init-data 1608111860)
                                   {:now now-ms})]
      (is (string? (:token r)))
      (is (= "owner" (:role r)))
      (is (pos? (:expires r)))))
  (testing "stale init data is rejected even for the owner"
    (is (= {:error :bad-init-data}
           (miniapp/authenticate! {:telegram {:token bot-token
                                              :allowed-user-ids [1608111860]}}
                                  (init-data 1608111860)
                                  {:now (+ now-ms (* 48 60 60 1000))})))))
