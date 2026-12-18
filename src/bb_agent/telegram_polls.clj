(ns bb-agent.telegram-polls
  "Telegram native Polls -> `bb-agent.taste` learning loop (ADR 0146).

   Sends non-anonymous Telegram polls (`sendPoll`), persists active poll metadata
   under `<home>/state/active-polls.edn`, and routes incoming `poll_answer` updates
   straight into `taste/record!` so every 1-tap vote trains taste with zero typing."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.taste :as taste]
            [bb-agent.telegram-delivery :as delivery]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private max-stored-polls 100)

(defn polls-state-path []
  (fs/path (config/home) "state" "active-polls.edn"))

(defn load-polls []
  (let [d (aio/read-edn-safe (polls-state-path) {})]
    (if (map? d) d {})))

(defn- save-poll! [poll-id entry]
  (aio/update-edn!
   (polls-state-path) {}
   (fn [m]
     (let [m* (assoc (or m {}) (str poll-id) entry)]
       (if (> (count m*) max-stored-polls)
         (into {} (take-last max-stored-polls (sort-by (comp :created-at val) m*)))
         m*)))))

(defn send-poll!
  "Send a native non-anonymous Telegram poll via Bot API `sendPoll` and register
   it in `active-polls.edn` so votes feed `bb-agent.taste`."
  ([telegram-cfg chat-id question options]
   (send-poll! telegram-cfg chat-id question options {}))
  ([telegram-cfg chat-id question options
    {:keys [thread-id taste-domain allows-multiple?] :as opts}]
   (let [q (str/trim (str (or question "")))
         clean-opts (->> options (map #(str/trim (str %))) (remove str/blank?) (take 10) vec)]
     (cond
       (str/blank? q) {:ok? false :error "send_poll requires a non-empty question"}
       (< (count clean-opts) 2) {:ok? false :error "send_poll requires at least 2 options"}
       :else
       (let [runtime (merge delivery/default-runtime (select-keys opts [:transport :sleep-fn]))
             base (str/replace (or (:base-url telegram-cfg) "https://api.telegram.org") #"/+$" "")
             url (str base "/bot" (:token telegram-cfg) "/sendPoll")
             body (cond-> {:chat_id chat-id
                           :question (subs q 0 (min 300 (count q)))
                           :options (mapv (fn [o] {:text (subs o 0 (min 100 (count o)))}) clean-opts)
                           :is_anonymous false}
                    thread-id (assoc :message_thread_id thread-id)
                    allows-multiple? (assoc :allows_multiple_answers true))
             resp ((:transport runtime) url {:headers {"content-type" "application/json"}
                                             :body (json/generate-string body)
                                             :throw false})
             parsed (try (json/parse-string (:body resp) true) (catch Exception e (recovered/report! :bb-agent.telegram-polls/send-poll! e)))]
         (if (and (map? parsed) (true? (:ok parsed)))
           (let [msg (:result parsed)
                 pid (get-in msg [:poll :id])
                 entry {:poll-id pid
                        :message-id (:message_id msg)
                        :chat-id chat-id
                        :thread-id thread-id
                        :question q
                        :options clean-opts
                        :taste-domain (or taste-domain :telegram-poll)
                        :created-at (System/currentTimeMillis)}]
             (when pid (save-poll! pid entry))
             (assoc entry :ok? true))
           {:ok? false :error (or (:description parsed) (str "HTTP " (:status resp)))}))))))

(defn handle-poll-answer!
  "Process a Telegram `poll_answer` update: look up the poll in `active-polls.edn`
   and record each selected option into `bb-agent.taste/record!`."
  [_cfg poll-answer]
  (when-let [pid (:poll_id poll-answer)]
    (let [polls (load-polls)
          meta-p (get polls (str pid))
          opt-ids (vec (or (:option_ids poll-answer) []))]
      (if-not (and meta-p (seq opt-ids))
        {:recorded? false :poll-id (str pid)}
        (let [opts (:options meta-p)
              chosen (vec (keep #(get opts (long %)) opt-ids))
              domain (or (:taste-domain meta-p) :telegram-poll)
              q (:question meta-p)]
          (doseq [choice chosen]
            (taste/record! {:rule (str q " -> prefer " choice)
                            :polarity :prefer
                            :domain domain
                            :source :telegram-poll
                            :confidence 0.8}))
          {:recorded? (boolean (seq chosen))
           :poll-id (str pid)
           :domain domain
           :chosen chosen})))))

(defn run-poll-tool
  "Tool entrypoint for `telegram_poll`: sends a native Telegram poll wired into
   the `bb-agent.taste` learning loop."
  [{:keys [question options domain allows_multiple]} cfg]
  (let [tcfg (:telegram cfg)
        {:keys [chat-id thread-id]} (:telegram/send-context cfg)]
    (if (or (nil? tcfg) (nil? chat-id))
      {:tool/name "telegram_poll"
       :status :error
       :executed? false
       :error/message "telegram_poll requires an active Telegram chat context."}
      (let [res (send-poll! tcfg chat-id question options
                            {:thread-id thread-id
                             :taste-domain (when (and domain (not (str/blank? (str domain))))
                                             (keyword (str domain)))
                             :allows-multiple? (boolean allows_multiple)})]
        (if (:ok? res)
          {:tool/name "telegram_poll"
           :status :ok
           :executed? true
           :poll-id (:poll-id res)
           :message-id (:message-id res)
           :output (str "Sent Telegram poll (" (:poll-id res) ") — votes will auto-record into taste ("
                        (name (or (:taste-domain res) :telegram-poll)) ").")}
          {:tool/name "telegram_poll"
           :status :error
           :executed? true
           :error/message (:error res)})))))
