(ns bb-agent.test-miniapp-signing
  "An INDEPENDENT ORACLE for Telegram Mini App initData signatures.

   Deliberately does not require bb-agent.telegram-miniapp: if the production
   code gets the algorithm wrong (reversed key/message pair, String round-trip
   of the derived key, wrong field ordering), these tests must go red rather
   than agreeing with the bug. The JDK primitives are used directly."
  (:require [cheshire.core :as json]
            [clojure.string :as str])
  (:import (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(defn- hmac-str ^bytes [^String key ^String msg]
  (let [mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. (.getBytes key "UTF-8") "HmacSHA256")))]
    (.doFinal mac (.getBytes msg "UTF-8"))))

(defn- hmac-bytes ^bytes [^bytes key-bytes ^String msg]
  (let [mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. key-bytes "HmacSHA256")))]
    (.doFinal mac (.getBytes msg "UTF-8"))))

(defn- hex [^bytes bs]
  (apply str (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn sign
  "Sign a data-check-string exactly as Telegram documents it: HMAC-SHA256 with
   key=\"WebAppData\" and message=bot_token, then HMAC-SHA256 with that digest
   as raw bytes over the sorted, newline-joined fields."
  [token data-check-string]
  (hex (hmac-bytes (hmac-str "WebAppData" token) data-check-string)))

(defn init-data
  "Build a signed initData string. `fields` is a string->string map without
   :hash; `opts` may carry :auth-date (unix seconds) for staleness tests."
  ([token fields] (init-data token fields {}))
  ([token fields {:keys [auth-date]}]
   (let [all (cond-> fields
               auth-date (assoc "auth_date" (str auth-date)))
         dcs (str/join "\n" (map (fn [[k v]] (str k "=" v)) (sort-by key all)))
         hash (sign token dcs)]
     (str (str/join "&" (map (fn [[k v]] (str k "=" (java.net.URLEncoder/encode v "UTF-8")))
                             (sort-by key all)))
          "&hash=" hash))))

(defn user-json [user-id] (json/generate-string {:id user-id :first_name "Moe"}))
