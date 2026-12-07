(ns bb-agent.telegram-miniapp
  "Telegram Mini App bridge for the web deck.

   Telegram hands a Mini App a signed `initData` query string. We verify it
   against the bot token (HMAC-SHA256 over a data-check-string, keyed by
   HMAC-SHA256(\"WebAppData\", bot-token)), map the Telegram user to a deck
   role, and mint a normal deck session. The deck itself is unchanged: same
   columns, same API, same auth gate — only the way a token is obtained
   differs.

   Fail-closed by construction: no token, no allowlist match, or stale
   `auth_date` yields nil, never a guest role."
  (:require [bb-agent.web-auth :as auth]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import (javax.crypto Mac)
           (javax.crypto.spec SecretKeySpec)))

(def ^:private max-init-data-age-ms (* 24 60 60 1000))

(defn- hmac-bytes
  "HMAC-SHA256 with a raw byte[] key. Deliberately NOT an overload of the
   String-key version: Clojure cannot pick an arity by type hint, so two
   2-arity definitions collapse to whichever was declared last and the
   derived signing key silently round-trips through a String — corrupting
   every key byte above 0x7F and producing a valid-looking hash that verifies
   nothing."
  ^bytes [^bytes key-bytes ^String msg]
  (let [mac (doto (Mac/getInstance "HmacSHA256")
              (.init (SecretKeySpec. key-bytes "HmacSHA256")))]
    (.doFinal mac (.getBytes msg "UTF-8"))))

(defn derive-secret
  "Telegram's documented derivation, as bytes: the signing key is
   HMAC-SHA256(key=\"WebAppData\", message=bot_token) — the literal string is
   the KEY and the token is the MESSAGE. Getting that pair backwards produces
   a perfectly valid HMAC that verifies nothing, which is why the test signs
   with an independent oracle instead of calling this function."
  ^bytes [bot-token]
  (hmac-bytes (.getBytes "WebAppData" "UTF-8") (str bot-token)))

(defn- hex [^bytes bs]
  (apply str (map #(format "%02x" (bit-and 0xff %)) bs)))

(defn data-check-string
  "Every field except `hash`, sorted by key, joined with newlines. Telegram's
   signature covers exactly this string; `signature` (Ed25519, newer clients)
   is included as an ordinary field when present."
  [fields]
  (->> fields
       (remove (fn [[k _]] (= k "hash")))
       (sort-by key)
       (map (fn [[k v]] (str k "=" v)))
       (str/join "\n")))

(defn parse-init-data
  "`k=v&k=v` -> {\"k\" \"v\"} with URL decoding. Returns nil on malformed input
   or a duplicate key (an ambiguity we refuse to resolve)."
  [init-data]
  (when (and (string? init-data) (not (str/blank? init-data)))
    (let [pairs (str/split init-data #"&")
          decoded (map (fn [p]
                         (let [i (str/index-of p "=")]
                           (when i
                             [(java.net.URLDecoder/decode (subs p 0 i) "UTF-8")
                              (java.net.URLDecoder/decode (subs p (inc i)) "UTF-8")])))
                       pairs)]
      (when (every? some? decoded)
        (let [m (into {} decoded)]
          (when (= (count m) (count decoded)) m))))))

(defn- parse-user [s]
  (when s
    (try
      (let [raw (json/parse-string s true)]
        (when-let [id (:id raw)]
          {:id (long id)
           :first-name (:first_name raw)
           :username (:username raw)}))
      (catch Exception _ nil))))

(defn validate-init-data!
  "Verify `init-data` against `bot-token`. Returns {:user {...} :auth-date ms}
   on success, nil on any failure — bad signature, missing fields, future or
   stale auth_date, unparseable user. Never throws."
  ([bot-token init-data] (validate-init-data! bot-token init-data {}))
  ([bot-token init-data {:keys [now max-age-ms]}]
   (when (and (string? bot-token) (not (str/blank? bot-token)))
     (when-let [fields (parse-init-data init-data)]
       (let [provided (get fields "hash")
             expected (hex (hmac-bytes (derive-secret bot-token)
                                       (data-check-string fields)))
             auth-date (some-> (get fields "auth_date") parse-long)
             now (or now (System/currentTimeMillis))
             max-age (or max-age-ms max-init-data-age-ms)]
          (when (and provided
                     (= (count provided) (count expected))
                     (java.security.MessageDigest/isEqual
                      (.getBytes (str/lower-case provided) "UTF-8")
                      (.getBytes expected "UTF-8"))
                    auth-date
                    (<= (* 1000 auth-date) (+ now 60000))
                    (< (- now (* 1000 auth-date)) max-age))
           (when-let [user (parse-user (get fields "user"))]
             {:user user
              :auth-date auth-date
              :query-id (get fields "query_id")})))))))

(defn role-for
  "Allowlist -> deck role. Members get :owner (the deck's write role); anyone
   else gets nil. A missing/empty allowlist denies everyone — the safe
   direction, because the failure mode of the other direction is a stranger
   with write access to the cockpit."
  [user-id {:keys [allowed-user-ids]}]
  (when (and user-id (some #(= (long %) (long user-id)) allowed-user-ids))
    :owner))

(defn deck-url
  "The Mini App URL. Telegram requires HTTPS in production; we do not invent
   a tunnel, we report the configured value or nil. Accepts either a top-level
   :public-url or :miniapp {:deck-url ...} so the knob can live next to the
   other Telegram settings."
  [cfg]
  (let [raw (or (:public-url cfg) (get-in cfg [:miniapp :deck-url]))]
    (when-not (str/blank? raw)
      (str (str/replace raw #"/+$" "") "/?miniapp=1"))))

(defn deck-button
  "Inline keyboard with a web_app button, or nil when no public URL is
   configured — a button that opens nothing is worse than no button."
  [miniapp-cfg]
  (when-let [url (deck-url miniapp-cfg)]
    {:inline_keyboard [[{:text "🎛 Open the deck" :web_app {:url url}}]]}))

(defn authenticate!
  "Verify initData and mint a deck session. Returns {:token :expires :role}
   or a failure keyword map: :no-config, :bad-init-data, :not-allowed.

   `opts` carries :now for deterministic tests; production passes nothing and
   gets the real clock. The clock is a parameter rather than a hidden
   `System/currentTimeMillis` call so staleness can be proven, not assumed."
  ([cfg init-data] (authenticate! cfg init-data {}))
  ([cfg init-data opts]
   (let [tg (:telegram cfg)
         token (:token tg)]
     (if-not (and token (:allowed-user-ids tg))
       {:error :no-config}
       (if-let [{:keys [user]} (validate-init-data! token init-data opts)]
         (if-let [role (role-for (:id user) tg)]
           (auth/mint-role-session! role)
           {:error :not-allowed :user-id (:id user)})
         {:error :bad-init-data})))))
