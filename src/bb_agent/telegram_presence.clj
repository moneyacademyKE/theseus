(ns bb-agent.telegram-presence
  "Fire-and-forget Telegram presence signals: the typing indicator and the
   message reaction ack.

   Enhancers only — a rejected or failing signal is surfaced as data
   ({:ok bool :status n :description s}) and never blocks the turn it
   decorates. HTTP is injectable for deterministic tests."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.http-client :as http]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def default-ack-emoji "👌")

(defn- api-url
  [{:keys [base-url token]} method]
  (str (str/replace (or base-url "https://api.telegram.org") #"/+$" "")
       "/bot" token "/" method))

(defn- parse-response
  [status body]
  (let [parsed (try
                 (json/parse-string body keyword)
                 (catch Exception e (recovered/report! :bb-agent.telegram-presence/parse-response e)))]
    (merge {:ok (and (map? parsed)
                     (true? (:ok parsed))
                     (>= status 200)
                     (< status 300))
            :status status}
           (select-keys parsed [:description]))))

(defn send-signal!
  "POST one presence signal to the Bot API with a bounded timeout (default 5s).
   Returns response data and never throws: network failures collapse into
   {:ok false :error msg}."
  ([cfg method body] (send-signal! cfg method body {}))
  ([cfg method body {:keys [transport]}]
   (try
     (let [timeout-ms (long (or (:presence-timeout-ms cfg) 5000))
           post (or transport
                    (fn [url request]
                      (http/post url (assoc request :throw false :timeout timeout-ms))))
           {:keys [status body]} (post (api-url cfg method)
                                       {:headers {"content-type" "application/json"}
                                        :body (json/generate-string body)})]
       (parse-response status body))
     (catch Exception e
       {:ok false :status nil :error (.getMessage e)}))))

(defn typing!
  "Announce typing for chat-id, routed to thread-id when present."
  ([cfg chat-id] (typing! cfg chat-id {}))
  ([cfg chat-id {:keys [thread-id] :as opts}]
   (send-signal! cfg "sendChatAction"
                 (cond-> {:chat_id chat-id :action "typing"}
                   thread-id (assoc :message_thread_id thread-id))
                 opts)))

(defn with-typing-heartbeat
  "Run f while refreshing the typing indicator every :typing-heartbeat-ms
   (default 4000). Telegram's typing TTL is ~5s, so a one-shot indicator
   dies on any real turn. Fire-and-forget like every presence signal: a
   failing beat backs off geometrically (5s..30s) so an outage isn't spammed,
   and teardown never blocks the turn's final reply."
  [cfg chat-id opts f]
  (if-not (:typing-indicator cfg true)
    (f)
    (let [stop (atom false)
          interval (long (or (:typing-heartbeat-ms cfg) 4000))
          backoff-base (long (or (:typing-backoff-base-ms cfg) 5000))
          beat (future
                 (loop [failures 0]
                   (when-not @stop
                     (let [res (typing! cfg chat-id opts)
                           ok? (true? (:ok res))
                           next-failures (if ok? 0 (inc failures))
                           wait-ms (if ok?
                                     interval
                                     (min 30000 (* backoff-base
                                                   (bit-shift-left 1 (min 3 failures)))))
                           deadline (+ (System/currentTimeMillis) wait-ms)]
                       (while (and (not @stop)
                                   (< (System/currentTimeMillis) deadline))
                         (Thread/sleep 25))
                       (recur next-failures)))))]
      (try
        (f)
        (finally
          (reset! stop true)
          (when (= ::timeout (deref beat 50 ::timeout))
            (future-cancel beat)))))))

(defn reaction!
  "Ack a received message with the ack emoji (or opts emoji)."
  ([cfg chat-id message-id] (reaction! cfg chat-id message-id {}))
  ([cfg chat-id message-id {:keys [emoji] :as opts}]
   (send-signal! cfg "setMessageReaction"
                 {:chat_id chat-id
                  :message_id message-id
                  :reaction [{:type "emoji" :emoji (or emoji default-ack-emoji)}]}
                 opts)))

(defn reaction-async!
  "Fire-and-forget async reaction ack so turn startup never blocks on Telegram."
  ([cfg chat-id message-id] (reaction-async! cfg chat-id message-id {}))
  ([cfg chat-id message-id opts]
   (future
     (try
       (reaction! cfg chat-id message-id opts)
       (catch Throwable _ {:ok false :error "reaction-async-failed"})))))
