(ns bb-agent.telegram-delivery
  "Checked Telegram sendMessage delivery.

   One result-aware ladder for every outbound reply: validate the Bot API
   response, retry only Retry-After (429) failures with a bounded attempt
   count and a strict inline wait cap, fall back once from a rejected HTML
   chunk to plain text, and surface terminal failures as data so callers
   never mistake silence for delivery. HTTP and sleep are injectable for
   deterministic tests."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.http-client :as http]
            [bb-agent.outbox :as outbox]
            [bb-agent.telegram-rich :as tr]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def max-attempts 3)
(def max-inline-wait-ms 30000)

(def default-timeout-ms 15000)

;; Prefer IPv4 when not explicitly overridden: api.telegram.org publishes AAAA
;; records that stall on IPv6-blackholed networks, causing 15s HttpTimeoutExceptions.
(when (nil? (System/getProperty "java.net.preferIPv4Stack"))
  (System/setProperty "java.net.preferIPv4Stack" "true"))

(defonce ^:private tg-http-client (atom nil))

(defn telegram-http-client
  "Dedicated HTTP/1.1 client for Telegram Bot API calls (5s connect timeout).
   Avoids half-open HTTP/2 multiplexed stream wedging in the shared default client."
  []
  (or @tg-http-client
      (swap! tg-http-client
             #(or % (http/client {:version :http1.1 :connect-timeout 5000})))))

(defn reset-telegram-http-client!
  "Drop the cached Telegram HTTP client after a timeout/IO failure so the next
   request opens a fresh TCP connection."
  []
  (reset! tg-http-client nil))

(def ^:private send-grace-ms
  ;; Don't let the drain overlap a live request still on the 429 retry ladder.
  (+ (* max-attempts default-timeout-ms)
     (* (dec max-attempts) max-inline-wait-ms)
     5000))

(def default-runtime
  {:transport (fn [url request]
                (try
                  (http/post url (merge {:timeout default-timeout-ms
                                         :client (telegram-http-client)}
                                        request
                                        {:throw false}))
                  (catch Exception e
                    (when (or (instance? java.net.http.HttpTimeoutException e)
                              (instance? java.io.IOException e))
                      (reset-telegram-http-client!))
                    (throw e))))
   :sleep-fn (fn [ms] (Thread/sleep (long ms)))})

(defn- safe-long
  [value]
  (cond
    (int? value) value
    (string? value) (parse-long (str/trim value))
    :else nil))

(defn- rate-limit?
  [failure]
  (and (= 429 (:status failure))
       (pos? (or (:retry-after failure) 0))))

(defn- deliver-failure
  [failure {:keys [chat-id thread-id attempts]}]
  (let [data {:telegram/delivery? true
              :failure/kind (if (rate-limit? failure) :rate-limited :terminal)
              :failure/status (:status failure)
              :failure/retry-after (:retry-after failure)
              :failure/description (:description failure)
              :chat-id chat-id
              :thread-id thread-id
              :attempts attempts}]
    (throw (ex-info (str "Telegram delivery failed: " (name (:failure/kind data)))
                    data))))

(defn- parse-response
  [{:keys [status body]}]
  (let [parsed (try
                 (json/parse-string body keyword)
                 (catch Exception e (recovered/report! :bb-agent.telegram-delivery/parse-response e)))
        ok? (and (map? parsed)
                 (true? (:ok parsed))
                 (>= status 200)
                 (< status 300))]
    (if ok?
      {:ok true
       :message-id (get-in parsed [:result :message_id])
       :message-ids (when (vector? (:result parsed)) (mapv :message_id (:result parsed)))}
      {:ok false
       :status (if (and (<= 200 status 299) (false? (:ok parsed)))
                 (or (safe-long (:error_code parsed)) status)
                 status)
       :retry-after (safe-long (get-in parsed [:parameters :retry_after]))
       :description (:description parsed)})))

(defn- request-body
  [chat-id text {:keys [parse-mode thread-id reply-to-message-id reply-markup]}]
  (cond-> {:chat_id chat-id
           :text text}
    parse-mode (assoc :parse_mode parse-mode)
    thread-id (assoc :message_thread_id thread-id)
    reply-to-message-id (assoc :reply_parameters {:message_id reply-to-message-id})
    reply-markup (assoc :reply_markup (json/generate-string reply-markup))))

(defn- api-request-url
  [{:keys [base-url token]} method]
  (str (str/replace (or base-url "https://api.telegram.org") #"/+$" "")
       "/bot" token "/" method))

(defn post-api
  "One result-aware ladder for any Bot API POST: validate the response,
   retry only Retry-After failures, throw structured terminal data.
   `request` is the raw http-client request map (JSON body or multipart).
   Public so sibling senders (uploads) ride the same ladder instead of
   growing a second one."
  [cfg method request {:keys [chat-id thread-id]} {:keys [transport sleep-fn]}]
  (loop [attempt 1]
    (let [failure (parse-response
                   (transport (api-request-url cfg method)
                              (assoc request :throw false)))]
      (cond
        (:ok failure)
        (cond-> {:attempts attempt :message-id (:message-id failure)}
          (:message-ids failure) (assoc :message-ids (:message-ids failure)))

        (and (rate-limit? failure) (< attempt max-attempts))
        (do (sleep-fn (min (* 1000 (or (:retry-after failure) 5))
                           max-inline-wait-ms))
            (recur (inc attempt)))

        :else
        (deliver-failure failure
                         {:chat-id chat-id
                          :thread-id thread-id
                          :attempts attempt})))))

(defn- post-message
  "Persist exactly one intent before a live attempt. Transport failures leave
   that record for the drain. Confirmed delivery and definitive rejection both
   retire it; an unconfirmed send is not an exactly-once Telegram operation."
  [cfg chat-id text opts {:keys [return-queued?] :as runtime}]
  (let [body (request-body chat-id text opts)
        routing {:chat-id chat-id :thread-id (:thread-id opts)}
        intent-id (try
                    (outbox/enqueue! cfg {:method "sendMessage" :params body
                                          :routing routing :grace-ms send-grace-ms})
                    (catch Exception e
                      (println (str "outbox enqueue failed (sending anyway): "
                                    (.getMessage e)
                                    " @ " (java.time.Instant/now)))
                      (flush)
                      nil))
        result (try
                 (post-api cfg "sendMessage"
                           {:headers {"content-type" "application/json"}
                            :body (json/generate-string body)}
                           routing runtime)
                 (catch Exception e
                   (if (outbox/terminal-error? e)
                     (do (when intent-id (outbox/ack! cfg intent-id))
                         (throw e))
                     (let [marked (when intent-id
                                    (try (outbox/mark-attempt! cfg intent-id)
                                         (catch Exception e (recovered/report! :bb-agent.telegram-delivery/post-message e))))]
                       (if (and return-queued? (pos? (or marked 0)))
                         {:ok true :queued? true :intent-id intent-id}
                         (throw e))))))]
    (when (and intent-id (not (:queued? result)))
      (outbox/ack! cfg intent-id))
    result))

(def ^:private pre-code-re #"(?s)<(pre|code)[^>]*>(.*?)</\1>")
(def ^:private link-re #"(?s)<a\s+href=\"([^\"]+)\"[^>]*>(.*?)</a>")
(def ^:private tag-re #"(?s)<[^>]+>")

(defn- preserve-pre-code
  [[_ _ body]]
  (str " " (str/trim body) " "))

(defn- preserve-link
  [[_ href body]]
  (str body " (" href ")"))

(defn to-plain
  "Strip Telegram HTML to safe plain text: pre/code keep spacing, links keep
   their target in parentheses, entities decode, tags drop. Pure."
  [html]
  (when (some? html)
    (let [decoded (-> html
                      (str/replace "&lt;" "<")
                      (str/replace "&gt;" ">")
                      (str/replace "&quot;" "\"")
                      (str/replace "&#39;" "'")
                      (str/replace "&amp;" "&"))
          stripped (-> decoded
                       (str/replace pre-code-re preserve-pre-code)
                       (str/replace link-re preserve-link)
                       (str/replace tag-re ""))]
      (str/trim (str/replace stripped #"\s+" " ")))))

(defn- markup-rejection?
  [error]
  (let [data (ex-data error)
        description (str/lower-case (or (:failure/description data) ""))]
    (and (= :terminal (:failure/kind data))
         (= 400 (:failure/status data))
         (or (str/includes? description "parse entities")
             (str/includes? description "can't parse")
             (str/includes? description "unsupported start tag")
             (str/includes? description "wrong tag")
             (str/includes? description "entity")))))

(defn- send-with-fallback
  [cfg chat-id text {:keys [parse-mode] :as opts} runtime]
  (try
    (post-message cfg chat-id text opts runtime)
    (catch Exception error
      (if (and (= "HTML" parse-mode) (markup-rejection? error))
        (post-message cfg chat-id (to-plain text)
                      (dissoc opts :parse-mode) runtime)
        (throw error)))))

(defn send-message!
  "Send one plain text message through the bounded ladder. `:reply-markup`
   attaches an inline keyboard (serialized once, on the JSON body).
   Returns {:attempts n :message-id id} or throws structured failure data."
  ([cfg chat-id text] (send-message! cfg chat-id text {}))
  ([cfg chat-id text opts]
   (let [runtime (select-keys opts [:transport :sleep-fn])
         delivery-opts (apply dissoc opts (keys runtime))]
     (post-message cfg chat-id text delivery-opts
                   (merge default-runtime runtime)))))

(defn answer-callback-query!
  "Answer a callback query so the clicker's spinner stops. The text is the
   truthful receipt shown as a toast. Rides the bounded ladder."
  ([cfg callback-query-id text] (answer-callback-query! cfg callback-query-id text {}))
  ([cfg callback-query-id text opts]
   (post-api cfg "answerCallbackQuery"
             {:headers {"content-type" "application/json"}
              :body (json/generate-string
                     {:callback_query_id callback-query-id :text text})}
             {}
             (merge default-runtime (select-keys opts [:transport :sleep-fn])))))

(defn edit-message-text!
  "Replace a sent message's text and update its inline keyboard (defaults to
   empty `{}` so a decided approval or settled flow clears buttons). Rides
   the bounded ladder. Treats benign `400 message is not modified` as a
   harmless no-op so duplicate edits never abort a turn (ADR 0269)."
  ([cfg chat-id message-id text] (edit-message-text! cfg chat-id message-id text {}))
  ([cfg chat-id message-id text {:keys [parse-mode reply-markup timeout-ms] :as opts}]
   (try
     (post-api cfg "editMessageText"
               (cond-> {:headers {"content-type" "application/json"}
                        :body (json/generate-string
                               (cond-> {:chat_id chat-id
                                        :message_id message-id
                                        :text text
                                        :reply_markup (or reply-markup {})}
                                 parse-mode (assoc :parse_mode parse-mode)))}
                 timeout-ms (assoc :timeout timeout-ms))
               {:chat-id chat-id}
               (merge default-runtime (select-keys opts [:transport :sleep-fn])))
     (catch Exception e
       (let [desc (str/lower-case (str (or (:failure/description (ex-data e)) (.getMessage e) "")))]
         (if (str/includes? desc "message is not modified")
           {:ok true :not-modified? true :message-id message-id}
           (throw e)))))))

(defn send-html!
  "Send an HTML message, split into Telegram-safe chunks. Every chunk rides
   the bounded ladder; a chunk rejected as markup falls back once to plain
   text through the same ladder. A terminal failure stops the sequence and
   throws. Returns delivered chunk results in order."
  ([cfg chat-id html opts]
   (let [runtime (select-keys opts [:transport :sleep-fn :split-fn])
         delivery-opts (apply dissoc opts (keys runtime))]
     (send-html! cfg chat-id html delivery-opts runtime)))
  ([cfg chat-id html
    {:keys [reply-to-message-id] :as opts}
    {:keys [split-fn] :or {split-fn tr/split-message-html-safe} :as runtime}]
   (let [runtime (dissoc (merge default-runtime runtime) :split-fn)]
     (loop [[chunk & more] (split-fn html)
            index 0
            delivered []]
       (if chunk
         (let [result (send-with-fallback
                       cfg chat-id chunk
                       (assoc opts
                              :parse-mode "HTML"
                              :reply-to-message-id (when (zero? index)
                                                     reply-to-message-id))
                       runtime)]
           (recur more (inc index) (conj delivered result)))
         delivered)))))

(defn edit-html-splitting!
  "Replace a sent message with the first chunk of `html`, then deliver every
   remaining chunk as a follow-up message.

   An edit alone can only carry one message's worth of text, so editing a long
   reply silently drops everything past Telegram's per-chunk cap. Splitting
   here keeps the stale-reply replacement honest and the tail visible.
   Returns every delivered result in order."
  ([cfg chat-id message-id html] (edit-html-splitting! cfg chat-id message-id html {}))
  ([cfg chat-id message-id html opts]
   (let [runtime (select-keys opts [:transport :sleep-fn :split-fn])
         delivery-opts (apply dissoc opts (keys runtime))]
     (edit-html-splitting! cfg chat-id message-id html delivery-opts runtime)))
  ([cfg chat-id message-id html opts
    {:keys [split-fn] :or {split-fn tr/split-message-html-safe} :as runtime}]
   (let [runtime (dissoc (merge default-runtime runtime) :split-fn)
         edit-opts (assoc opts
                          :parse-mode "HTML"
                          :transport (:transport runtime)
                          :sleep-fn (:sleep-fn runtime))
         [head & tail] (vec (split-fn html))]
     (if-not head
       []
       (into [(edit-message-text! cfg chat-id message-id head edit-opts)]
             (mapv (fn [chunk]
                     (send-with-fallback
                      cfg chat-id chunk
                      (assoc opts :parse-mode "HTML" :reply-to-message-id nil)
                      runtime))
                   tail))))))


(defn send-or-enqueue!
  "Send a notice, or return {:ok true :queued? true :intent-id id} for the
   same persisted intent if the live send failed transiently. Permanent
   rejections and failures without a retry record surface to the caller."
  ([cfg chat-id text] (send-or-enqueue! cfg chat-id text {}))
  ([cfg chat-id text opts]
   (post-message cfg chat-id text opts
                 (merge default-runtime (select-keys opts [:transport :sleep-fn])
                        {:return-queued? true}))))

;; ── Mechanical `.md` Offload Backstop (ADR 0144) ────────────────────────────

(def default-md-offload-chars
  "Replies longer than this threshold automatically offload their full Markdown
   body to an attached `.md` document, leaving only the compass excerpt in chat."
  1800)

(def ^:private compass-max-chars 650)

(defn- compass-excerpt
  "Extract the punchy opening compass from a long Markdown reply, stopping at a
   clean paragraph or sentence boundary without slicing inside a code fence."
  [text]
  (let [trimmed (str/trim (str text))
        paras (remove str/blank? (str/split trimmed #"\r?\n\r?\n"))
        first-p (first paras)
        candidate (if (and first-p (<= (count first-p) compass-max-chars)
                           (not (str/includes? first-p "```")))
                    (let [second-p (second paras)
                          combined (when (and second-p
                                              (not (str/starts-with? (str/trim second-p) "#"))
                                              (not (str/includes? second-p "```"))
                                              (<= (+ (count first-p) 2 (count second-p)) compass-max-chars))
                                     (str first-p "\n\n" second-p))]
                      (or combined first-p))
                    (let [head (subs trimmed 0 (min compass-max-chars (count trimmed)))
                          fence-idx (str/index-of head "```")
                          safe (if (and fence-idx (pos? fence-idx))
                                 (str/trim (subs head 0 fence-idx))
                                 head)]
                      (str (str/trim safe) "…")))]
    (str/trim candidate)))

(defn plan-md-offload
  "Deliver replies inline by default (never truncating or chopping into excerpts,
   ADR 0153). Only offloads long Markdown (> `:md-offload-chars`, default 1800)
   to an attached `.md` file when explicitly opted in via `{:md-offload? true}`."
  ([text] (plan-md-offload text {}))
  ([text {:keys [md-offload? md-offload-chars] :or {md-offload? false}}]
   (let [raw (str (or text ""))
         threshold (max 400 (long (or md-offload-chars default-md-offload-chars)))]
     (if (and (true? md-offload?)
              (> (count raw) threshold))
       (let [filename (str "reply-" (random-uuid) ".md")
             compass (str (compass-excerpt raw)
                          "\n\n📎 Full report attached (`" filename "`).")]
         {:offload? true
          :filename filename
          :compass-text compass
          :full-markdown raw})
       {:offload? false
        :text raw}))))
