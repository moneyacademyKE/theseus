(ns bb-agent.telegram-social-video
  "Opt-in, operator-scoped social video intake and an at-most-once send boundary."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session-lane :as lane]
            [bb-agent.social-video :as video]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-guard :as guard]
            [bb-agent.userbot :as userbot]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- state-path [name]
  (str (fs/path (config/home) "state" "social-video" name)))

(defn route-path [] (state-path "route.edn"))

(defn- route [] (aio/read-edn-safe (route-path) nil))

(defn- route-user-ids [{:keys [user-id user-ids] :as rule}]
  (let [ids (if (contains? rule :user-ids) user-ids [user-id])]
    (when (and (or (vector? ids) (set? ids)) (seq ids) (every? pos-int? ids))
      (set ids))))

(defn- route-user? [cfg rule user-id]
  (and (contains? (route-user-ids rule) user-id) (guard/operator? cfg user-id)))

(defn- authorized-route? [cfg {:keys [chat-id topic-id publisher-id since] :as rule}]
  (and (integer? chat-id) (neg? chat-id)
       (integer? topic-id) (<= 2 topic-id Integer/MAX_VALUE)
       (pos-int? since) (or (nil? publisher-id) (pos-int? publisher-id))
       (some #(guard/operator? cfg %) (route-user-ids rule))))

(defn- pinned-message? [{:keys [chat-id topic-id since]}
                        {:keys [chat date message_id from sender_chat] :as message}]
  (and (= chat-id (:id chat)) (= "supergroup" (:type chat))
       (= topic-id (group/topic-id message))
       (not (:is_bot from)) (nil? sender_chat)
       (pos-int? message_id) (integer? date) (>= date since)))

(defn- publisher-video? [{:keys [publisher-id] :as rule} message]
  (and (some? publisher-id) (= publisher-id (get-in message [:from :id]))
       (pinned-message? rule message)
       (or (:video message) (= "video/mp4" (get-in message [:document :mime_type])))))

(defn jobs-for [cfg {:keys [chat-id topic-id] :as rule} {:keys [message]}]
  (let [{:keys [from message_id text caption entities caption_entities]} message
        user-id (:id from)]
    (when (and (authorized-route? cfg rule) (pinned-message? rule message)
               (route-user? cfg rule user-id) (not (publisher-video? rule message)))
      (let [hidden-links (keep #(when (= "text_link" (:type %)) (:url %))
                               (concat entities caption_entities))]
        (mapv (fn [url] {:chat-id chat-id :topic-id topic-id :message-id message_id
                         :user-id user-id :url url})
              (video/links (str/join " " (concat [text caption] hidden-links))))))))

(defn- ledger-path [] (state-path "jobs.edn"))

(defn- read-ledger []
  ;; Fail closed on corruption: forgetting a :sending tombstone can re-upload.
  (let [path (ledger-path)
        state (aio/read-edn-safe path ::invalid)]
    (cond
      (map? state) state
      (not (fs/exists? path)) {}
      :else (throw (ex-info "Social video ledger cannot be read" {:reason :ledger})))))

(defn- change-ledger! [f]
  (let [path (ledger-path)]
    (aio/with-file-lock (str path ".lock")
      (fn []
        (let [before (read-ledger)
              after (f before)]
          (when (not= before after)
            (aio/write-private-file! path (pr-str after))))))))

(defn jobs [] (vals (read-ledger)))

(defn- job-key [{:keys [chat-id message-id url]}] [chat-id message-id url])

(defn partition-updates!
  "Persist new work BEFORE acknowledging a request. Return [ordinary-updates
   handled-updates]. Redeliveries and publisher videos are handled without queuing."
  [cfg updates]
  (let [rule (route)]
    (if-not (authorized-route? cfg rule)
      [updates []]
      (let [[ordinary handled queued]
            (reduce (fn [[ordinary handled queued] u]
                      (if (publisher-video? rule (:message u))
                        [ordinary (conj handled u) queued]
                        (if-let [requests (seq (jobs-for cfg rule u))]
                          [ordinary (conj handled u) (into queued requests)]
                          [(conj ordinary u) handled queued])))
                    [[] [] []] updates)]
        (when (seq queued)
          (change-ledger!
           (fn [state]
             (reduce (fn [s job]
                       (let [k (job-key job)]
                         (if (contains? s k) s
                             (assoc s k (assoc job :status :queued :since (:since rule))))))
                     state queued))))
        [ordinary handled]))))

(def ^:private notices
  {:unavailable "That post is private, restricted, or gone."
   :no-video "That post has no downloadable video (or it’s live)."
   :network "The platform did not respond after retrying."
   :timeout "The video took too long to process."
   :format "The available video formats could not be downloaded."
   :extractor "The platform’s downloader could not read that post."
   :share-link "That share link didn’t resolve to a supported video post."
   :dependency "A downloader dependency is missing on this Mac."
   :size "The playable video is too large for Telegram."
   :encode "The source could not be converted into a playable MP4."
   :userbot-busy "The userbot is busy. No video was posted."
   :upload-unconfirmed "I couldn’t confirm the upload. I won’t resend it automatically."})

(defn notify-failure! [cfg {:keys [chat-id topic-id message-id reason]}]
  ;; No topic fallback, no model, and no upstream error text in the group.
  (try
    (delivery/post-api
     (:telegram cfg) "sendMessage"
     {:headers {"content-type" "application/json"}
      :body (json/generate-string
             {:chat_id chat-id :message_thread_id topic-id
              :reply_parameters {:message_id message-id :allow_sending_without_reply true}
              :text (get notices reason "I couldn’t prepare a playable video from that link.")})}
     {:chat-id chat-id :thread-id topic-id} delivery/default-runtime)
    (catch Exception _
      (binding [*out* *err*] (println "[social-video] Could not post the failure notice.")))))

(defn- finish! [job status extra]
  (let [record (merge job {:status status} extra)]
    (change-ledger! #(assoc % (job-key job) record))
    record))

(defn- fail! [cfg job status reason]
  (let [record (finish! job status {:reason reason})]
    (binding [*out* *err*] (println "[social-video]" (:message-id job) (name reason)))
    (notify-failure! cfg record)
    record))

(defn- label [{:keys [title width height fps]}]
  (let [title (str/trim (str/replace (or title "Video") #"[\p{Cntrl}\s]+" " "))
        title (if (str/blank? title) "Video" title)
        res (when (and width height) (str (min width height) "p"))]
    (str (subs title 0 (min 180 (count title)))
         (when res (str " · " res (when (and fps (>= fps 48)) (Math/round (double fps))))))))

(def ^:private bot-api-video-max-bytes (* 45 1024 1024))

(defn- send-via-bot-api!
  "Fast HTTPS multipart upload via Telegram Bot API `sendVideo` for videos
   <= 45 MB (avoids MTProto userbot socket stalls while keeping native
   streaming playback in the target forum topic)."
  [cfg job {:keys [path width height duration] :as media}]
  (let [parts (cond-> [{:name "chat_id" :content (str (:chat-id job))}
                       {:name "message_thread_id" :content (str (:topic-id job))}
                       {:name "caption" :content (label media)}
                       {:name "supports_streaming" :content "true"}]
                (pos-int? width) (conj {:name "width" :content (str width)})
                (pos-int? height) (conj {:name "height" :content (str height)})
                (and (number? duration) (pos? (double duration)))
                (conj {:name "duration" :content (str (Math/round (double duration)))})
                :always (conj {:name "video" :content (io/file path)}))
        res (delivery/post-api (:telegram cfg) "sendVideo"
                               {:multipart parts :timeout 120000}
                               {:chat-id (:chat-id job) :thread-id (:topic-id job)}
                               delivery/default-runtime)]
    {:status :ok
     :data {:message_id (:message-id res)
            :topic_verified true
            :topic_id (:topic-id job)}}))

(defn- use-bot-api-fast-path? [cfg path]
  (and (not (str/blank? (str (get-in cfg [:telegram :token]))))
       (string? path)
       (fs/regular-file? path)
       (<= (fs/size path) bot-api-video-max-bytes)))

(defn- send! [cfg job {:keys [path width height duration] :as media}]
  (if (use-bot-api-fast-path? cfg path)
    (send-via-bot-api! cfg job media)
    (let [args {:action "upload-video" :chat (:chat-id job) :topic_id (:topic-id job)
                :file_path path :caption (label media) :width width :height height :duration duration}
          approved (assoc cfg :userbot/operator-approved? true)]
      (loop [attempt 1]
        (let [result (userbot/run-userbot-tool args approved)]
          ;; Only lock contention proves the sidecar never attempted a send.
          (if (and (:lock-busy? result) (< attempt 6))
            (do (Thread/sleep 3000) (recur (inc attempt)))
            result))))))

(defn- matching-route? [cfg rule job]
  (and (route-user? cfg rule (:user-id job))
       (= (select-keys rule [:chat-id :topic-id :since])
          (select-keys job [:chat-id :topic-id :since]))))

(defn- process-job! [cfg job]
  (let [started-send? (volatile! false)]
    (try
      (video/with-video!
       (:url job)
       (fn [media]
         (let [rule (route)
               live-cfg (config/load-config)]
           (if (and (authorized-route? live-cfg rule) (matching-route? live-cfg rule job))
             (do
               (finish! job :sending {})
               (vreset! started-send? true)
               (let [{:keys [status data lock-busy?]} (send! live-cfg job media)]
                 (cond
                   (and (= :ok status) (pos-int? (:message_id data))
                        (true? (:topic_verified data)) (= (:topic-id job) (:topic_id data)))
                   (finish! job :sent {:sent-id (:message_id data)})
                   lock-busy? (fail! cfg job :failed :userbot-busy)
                   :else (fail! cfg job :unconfirmed :upload-unconfirmed))))
             (finish! job :cancelled {})))))
      (catch Exception e
        (binding [*out* *err*]
          (println "[social-video]" (:message-id job) "exception:" (.getName (class e)) (.getMessage e)))
        (if @started-send?
          (fail! cfg job :unconfirmed :upload-unconfirmed)
          (fail! cfg job :failed (or (:reason (ex-data e)) :processing)))))))

(defn drain-one! [cfg]
  (when (authorized-route? cfg (route))
    (aio/with-file-lock (state-path "worker.lock")
      (fn []
        (let [rule (route)]
          (when (authorized-route? cfg rule)
            (when-let [job (->> (jobs)
                                (filter #(and (#{:sending :queued} (:status %))
                                              (matching-route? cfg rule %)))
                                (sort-by (juxt :message-id :url)) first)]
              (if (= :sending (:status job))
                (fail! cfg job :unconfirmed :upload-unconfirmed)
                (process-job! cfg job)))))))))

(defonce ^:private worker (delay (lane/make-lanes {:max-workers 1 :name-prefix "social-video"})))
(defonce ^:private working? (atom false))

(defn kick! [cfg]
  (when (and (authorized-route? cfg (route))
             (compare-and-set! working? false true))
    (lane/submit! @worker :social-video
      (fn []
        (try
          (loop [] (when (drain-one! (config/load-config)) (recur)))
          (catch Exception _
            (binding [*out* *err*] (println "[social-video] Worker paused; check the queue ledger.")))
          (finally (reset! working? false)))))))
