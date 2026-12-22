(ns bb-agent.telegram-social-video
  "Opt-in, operator-scoped social media intake and an at-most-once send boundary."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session-lane :as lane]
            [bb-agent.social-video :as video]
            [bb-agent.instagram-media :as instagram]
            [bb-agent.instagram-subscriptions :as subscriptions]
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

(defn channel-route-path [] (state-path "channel-route.edn"))

(defn instagram-channel-route-path [] (state-path "instagram-channel-route.edn"))

(defn creators-path [] (state-path "creators.edn"))

(defn creator-seen-path [] (state-path "creator-seen.edn"))

(def ^:private tiktok-video-url-re
  #"(?i)https?://(?:www\.|m\.)?tiktok\.com/@([A-Za-z0-9._-]+)/video/(\d+)")

(defn parse-tiktok-video-url
  "Extract {:handle :id :url :profile-url} from a canonical TikTok video URL, or nil."
  [url]
  (when-let [[_ handle vid] (and (string? url) (re-find tiktok-video-url-re (str/trim url)))]
    (let [h (str/lower-case handle)]
      {:handle h
       :id vid
       :url (str "https://www.tiktok.com/@" h "/video/" vid)
       :profile-url (str "https://www.tiktok.com/@" h)})))

(defn record-watched-creator!
  "Record a creator and seed the seen ledger with the submitted post ID."
  [url]
  (when-let [{:keys [handle id profile-url]} (parse-tiktok-video-url url)]
    (let [now (str (java.time.Instant/now))
          cpath (creators-path)
          spath (creator-seen-path)]
      (aio/with-file-lock (str cpath ".lock")
        (fn []
          (let [creators (or (aio/read-edn-safe cpath {}) {})
                old (get creators handle)
                entry (merge old {:handle handle :profile-url profile-url
                                  :added-at (or (:added-at old) now)})]
            (aio/write-private-file! cpath (pr-str (assoc creators handle entry))))))
      (aio/with-file-lock (str spath ".lock")
        (fn []
          (let [seen (or (aio/read-edn-safe spath {}) {})
                old (get seen handle {})
                ids (->> (cons id (:post-ids old)) (filter string?) distinct (take 500) vec)]
            (aio/write-private-file! spath (pr-str (assoc seen handle (assoc old :post-ids ids)))))))
      {:handle handle :id id :profile-url profile-url})))


(defn- verified-channel-route
  "Build a route only after verifying an allowed owner's admin authority and the bot's posting permission."
  [cfg chat-id]
  (let [api (requiring-resolve 'bb-agent.telegram-lifecycle/api-get)
        tg (:telegram cfg)
        req {:headers {"accept" "application/json"}}
        chat (get-in (api tg "getChat" (assoc req :query-params {:chat_id chat-id})) [:result])
        admins (get-in (api tg "getChatAdministrators" (assoc req :query-params {:chat_id chat-id})) [:result])
        owners (set (:allowed-user-ids tg))
        publisher (some (fn [{:keys [user status]}]
                          (when (and (contains? owners (:id user))
                                     (contains? #{"administrator" "creator"} status))
                            (:id user))) admins)
        bot (get-in (api tg "getMe" req) [:result])
        bot-member (get-in (api tg "getChatMember"
                                (assoc req :query-params {:chat_id chat-id :user_id (:id bot)})) [:result])]
    (when-not (and (= chat-id (:id chat)) (= "channel" (:type chat)) publisher
                   (= "administrator" (:status bot-member))
                   (true? (:can_post_messages bot-member)))
      (throw (ex-info "Channel route failed authority/posting preflight"
                      {:chat-id chat-id :chat-type (:type chat)
                       :owner-admin? (boolean publisher) :bot-status (:status bot-member)
                       :bot-can-post? (:can_post_messages bot-member)})))
    {:chat-id chat-id :destination-kind :channel :publisher-id publisher
     :user-id publisher :user-ids [publisher]
     :since (quot (System/currentTimeMillis) 1000)}))

(defn- target-route [r]
  (assoc r :target (if (= :channel (:destination-kind r))
                     {:chat-id (:chat-id r) :type :channel}
                     (cond-> {:chat-id (:chat-id r)}
                       (:topic-id r) (assoc :topic-id (:topic-id r))))))

(defn- channel-route-for [cfg path]
  (when-let [stored (aio/read-edn-safe path nil)]
    (let [publisher (:publisher-id stored)]
      (when (and (= :channel (:destination-kind stored))
                 (integer? (:chat-id stored)) (neg? (:chat-id stored))
                 (nil? (:topic-id stored))
                 (pos-int? publisher) (= publisher (:user-id stored))
                 (contains? (set (get-in cfg [:telegram :allowed-user-ids])) publisher)
                 (guard/operator? cfg publisher)
                 (pos-int? (:since stored)))
        (target-route stored)))))

(defn- persist-channel-route! [path saved]
  (aio/write-private-file! path (pr-str saved))
  (target-route saved))



(defn- route []
  (some-> (aio/read-edn-safe (route-path) nil) target-route))

(defn- channel-route [cfg]
  (channel-route-for cfg (channel-route-path)))







(defn instagram-channel-route
  "Read the separately registered Instagram channel; never fall back to the shared channel."
  [cfg]
  (some-> (channel-route-for cfg (instagram-channel-route-path))
          (assoc :platform :instagram)))

(defn register-channel-route!
  "Verify and persist the shared social-video channel."
  [cfg chat-id]
  (persist-channel-route! (channel-route-path) (verified-channel-route cfg chat-id)))

(defn register-instagram-channel-route!
  "Verify and persist an Instagram-only channel without altering the shared route."
  [cfg chat-id]
  (when (= chat-id (:chat-id (channel-route cfg)))
    (throw (ex-info "Instagram requires a separate channel" {:chat-id chat-id})))
  (let [path (instagram-channel-route-path)
        saved (verified-channel-route cfg chat-id)
        existing (instagram-channel-route cfg)]
    (if (= (select-keys saved [:chat-id :publisher-id])
           (select-keys existing [:chat-id :publisher-id]))
      existing
      (persist-channel-route! path (assoc saved :platform :instagram)))))

(defn- route-user-ids [{:keys [user-id user-ids] :as rule}]
  (let [ids (if (contains? rule :user-ids) user-ids [user-id])]
    (when (and (or (vector? ids) (set? ids)) (seq ids) (every? pos-int? ids))
      (set ids))))

(defn- route-user? [cfg rule user-id]
  (and (contains? (route-user-ids rule) user-id) (guard/operator? cfg user-id)))


(defn- authorized-route? [cfg {:keys [chat-id topic-id publisher-id since destination-kind target] :as rule}]
  (let [channel? (= :channel destination-kind)
        user-ids (route-user-ids rule)]
    (and (integer? chat-id) (neg? chat-id)
         (if channel?
           (and (nil? topic-id) (= :channel (:type target))
                (= chat-id (:chat-id target)) (pos-int? publisher-id)
                (route-user? cfg rule publisher-id))
           (and (integer? topic-id) (<= 2 topic-id Integer/MAX_VALUE)))
         (pos-int? since) (or (nil? publisher-id) (pos-int? publisher-id))
         (seq user-ids) (some #(guard/operator? cfg %) user-ids))))

(defn- active-routes [cfg]
  (filter #(authorized-route? cfg %)
          (keep identity [(instagram-channel-route cfg) (route) (channel-route cfg)])))

(defn- route-for-update [cfg update]
  (let [message (or (:channel_post update) (:message update))
        chat-id (get-in message [:chat :id])]
    (some #(when (= chat-id (:chat-id %)) %) (active-routes cfg))))


(defn- pinned-message? [{:keys [chat-id topic-id since destination-kind]}
                        {:keys [chat date message_id from sender_chat] :as message}]
  (let [channel? (= :channel destination-kind)
        destination? (if channel?
                       (and (= "channel" (:type chat))
                            (or (nil? sender_chat) (= chat-id (:id sender_chat))))
                       (and (= "supergroup" (:type chat))
                            (= topic-id (group/topic-id message))))]
    (and (= chat-id (:id chat)) destination?
         (if channel? true (and (not (:is_bot from)) (nil? sender_chat)))
         (pos-int? message_id) (integer? date) (>= date since))))

(defn- publisher-echo? [{:keys [publisher-id destination-kind platform] :as rule} message]
  (and (pinned-message? rule message)
       (if (and (= :channel destination-kind) (= :instagram platform))
         ;; Channel updates can omit :from. In Insta, only text posts request
         ;; downloads; captions belong to attachments, not the request lane.
         (some message [:caption :caption_entities :media_group_id :photo :video :document])
         (and (some? publisher-id) (= publisher-id (get-in message [:from :id]))
              (or (:video message) (= "video/mp4" (get-in message [:document :mime_type])))))))

(defn- accepts-url? [rule url]
  ;; `video/links` emits canonical www.instagram.com URLs for Instagram posts.
  (case (:platform rule)
    nil true
    :instagram (and (string? url) (str/starts-with? url "https://www.instagram.com/"))
    false))

(defn jobs-for [cfg {:keys [chat-id topic-id destination-kind publisher-id since platform] :as rule}
                {:keys [message channel_post]}]
  (let [channel-post? (some? channel_post)
        message (or channel_post message)
        submitter-id (if (= :channel destination-kind) publisher-id (get-in message [:from :id]))]
    (when (and (or (not channel-post?) (= :channel destination-kind))
               (authorized-route? cfg rule)
               (pinned-message? rule message)
               (route-user? cfg rule submitter-id)
               (not (publisher-echo? rule message)))
      (into []
            (comp (filter #(accepts-url? rule %))
                  (map (fn [url]
                         (cond-> {:chat-id chat-id :topic-id topic-id :message-id (:message_id message)
                                  :user-id submitter-id :url url}
                           (= :instagram platform) (assoc :platform :instagram)
                           (= :channel destination-kind)
                           (assoc :destination-kind :channel :publisher-id publisher-id :since since)))))
            (video/links (str/join " "
                                   (concat [(:text message) (:caption message)]
                                           (keep #(when (= "text_link" (:type %)) (:url %))
                                                 (concat (:entities message)
                                                         (:caption_entities message))))))))))

(defn route-destination [rule]
  (if (= :channel (:destination-kind rule))
    (:target rule)
    {:type :forum :chat-id (:chat-id rule) :topic-id (:topic-id rule)}))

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

(defn- job-key [{:keys [chat-id message-id url]}]
  (if-let [{:keys [handle id]} (parse-tiktok-video-url url)]
    [chat-id :tiktok handle id]
    [chat-id message-id url]))

(def ^:private in-flight-or-delivered-statuses
  #{:queued :sending :sent :unconfirmed})

(defn- same-tiktok-post? [a b]
  (let [pa (parse-tiktok-video-url (:url a))
        pb (parse-tiktok-video-url (:url b))]
    (and pa pb
         (= (:handle pa) (:handle pb))
         (= (:id pa) (:id pb)))))

(defn- already-delivered-tiktok? [state job]
  (let [{:keys [handle id]} (parse-tiktok-video-url (:url job))]
    (boolean
     (or (some (fn [previous]
                 (and (contains? in-flight-or-delivered-statuses (:status previous))
                      (same-tiktok-post? previous job)))
               (vals state))
         (some #(= id %)
               (:post-ids (get (or (aio/read-edn-safe (creator-seen-path) {}) {}) handle)))))))

(defn partition-updates!
  "Persist eligible link requests and acknowledge publisher echoes; return [ordinary handled]."
  [cfg updates]
  (let [routes (active-routes cfg)]
    (if (empty? routes)
      [updates []]
      (let [[ordinary handled queued]
            (reduce (fn [[ordinary handled queued] update]
                      (if-let [rule (route-for-update cfg update)]
                        (let [message (or (:channel_post update) (:message update))
                              requests (jobs-for cfg rule update)]
                          (cond
                            (seq requests) [ordinary (conj handled update) (into queued requests)]
                            (publisher-echo? rule message)
                            [ordinary (conj handled update) queued]
                            :else [(conj ordinary update) handled queued]))
                        [(conj ordinary update) handled queued]))
                    [[] [] []] updates)]
        (when (seq queued)
          (change-ledger!
           (fn [state]
             (reduce (fn [s job]
                       (let [k (job-key job)]
                         (if (or (contains? s k)
                                 (already-delivered-tiktok? s job))
                           s
                           (assoc s k (assoc job :status :queued :since (:since job))))))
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

(defn notify-failure! [cfg {:keys [chat-id topic-id message-id reason destination-kind]}]
  ;; No topic fallback, no model, and no upstream error text in the group.
  (try
    (let [channel? (= :channel destination-kind)
          thread-id (when-not channel? topic-id)
          target (if channel? {:type :channel :chat-id chat-id}
                     {:type :forum :chat-id chat-id :topic-id topic-id})]
      (delivery/post-api
       (:telegram cfg) "sendMessage"
       {:headers {"content-type" "application/json"}
        :body (json/generate-string
               (cond-> {:chat_id chat-id
                        :reply_parameters {:message_id message-id :allow_sending_without_reply true}
                        :text (get notices reason "I couldn’t prepare a playable video from that link.")}
                 thread-id (assoc :message_thread_id thread-id)))}
       target delivery/default-runtime))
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
  "Fast HTTPS multipart upload via Telegram Bot API sendVideo."
  [cfg job {:keys [path width height duration] :as media}]
  (let [channel? (= :channel (:destination-kind job))
        parts (cond-> [{:name "chat_id" :content (str (:chat-id job))}
                       {:name "caption" :content (label media)}
                       {:name "supports_streaming" :content "true"}]
                (not channel?) (conj {:name "message_thread_id" :content (str (:topic-id job))})
                (pos-int? width) (conj {:name "width" :content (str width)})
                (pos-int? height) (conj {:name "height" :content (str height)})
                (and (number? duration) (pos? (double duration)))
                (conj {:name "duration" :content (str (Math/round (double duration)))})
                :always (conj {:name "video" :content (io/file path)}))
        thread-id (when-not channel? (:topic-id job))
        res (delivery/post-api (:telegram cfg) "sendVideo"
                               {:multipart parts :timeout 120000}
                               {:chat-id (:chat-id job) :thread-id thread-id}
                               delivery/default-runtime)]
    {:status :ok
     :data (cond-> {:message_id (:message-id res)}
             channel? (assoc :destination_verified true)
             (not channel?) (assoc :topic_verified true :topic_id (:topic-id job)))}))

(defn- use-bot-api-fast-path? [cfg path]
  (and (not (str/blank? (str (get-in cfg [:telegram :token]))))
       (string? path)
       (fs/regular-file? path)
       (<= (fs/size path) bot-api-video-max-bytes)))

(defn- send-instagram-post! [cfg job post]
  (instagram/inspect-post-caption! post)
  (let [channel? (= :channel (:destination-kind job))
        ids (reduce
             (fn [confirmed {:keys [method payload]}]
               (let [expected (if (= method "sendMediaGroup") (count (get payload "media")) 1)
                     body (cond-> (assoc payload "chat_id" (:chat-id job))
                            (not channel?) (assoc "message_thread_id" (:topic-id job)))
                     result (delivery/post-api (:telegram cfg) method
                                               {:headers {"content-type" "application/json"
                                                          "x-no-retry-on-ambiguous" "true"}
                                                :body (json/generate-string body) :timeout 120000}
                                               {:chat-id (:chat-id job)
                                                :thread-id (when-not channel? (:topic-id job))}
                                               delivery/default-runtime)
                     batch-ids (or (:message-ids result) [(:message-id result)])]
                 (when-not (and (= expected (count batch-ids)) (every? pos-int? batch-ids)
                                (= expected (count (distinct batch-ids))))
                   (throw (ex-info "Instagram upload was not completely confirmed"
                                   {:reason :upload-unconfirmed})))
                 (into confirmed batch-ids)))
             [] (instagram/post-batches post))]
    {:status :ok
     :data (cond-> {:message_id (first ids) :message_ids ids}
             channel? (assoc :destination_verified true)
             (not channel?) (assoc :topic_verified true :topic_id (:topic-id job)))}))

(defn- send! [cfg job {:keys [path width height duration] :as media}]
  (if (= :channel (:destination-kind job))
    (send-via-bot-api! cfg job media)
    (if (use-bot-api-fast-path? cfg path)
      (send-via-bot-api! cfg job media)
      (let [args {:action "upload-video" :chat (:chat-id job) :topic_id (:topic-id job)
                  :file_path path :caption (label media) :width width :height height :duration duration}
            approved (assoc cfg :userbot/operator-approved? true)]
        (loop [attempt 1]
          (let [result (userbot/run-userbot-tool args approved)]
            (if (and (:lock-busy? result) (< attempt 6))
              (do (Thread/sleep 3000) (recur (inc attempt)))
              result)))))))

(defn- matching-route? [cfg rule job]
  (and (route-user? cfg rule (:user-id job))
       (= (:chat-id rule) (:chat-id job))
       (= (:topic-id rule) (:topic-id job))
       (accepts-url? rule (:url job))
       (or (nil? (:since job)) (= (:since rule) (:since job)))
       (if (= :channel (:destination-kind rule))
         (and (= :channel (:destination-kind job))
              (= (:publisher-id rule) (:publisher-id job)))
         true)))

(defn deliver-channel-video!
  "Download and upload a supported channel post once per TikTok video ID."
  [cfg chat-id url]
  (let [url (first (video/links url))
        rule (some #(when (and (= :channel (:destination-kind %)) (= chat-id (:chat-id %))) %)
                   (active-routes cfg))]
    (when-not (and rule url (accepts-url? rule url))
      (throw (ex-info "No authorized channel route for this post" {:chat-id chat-id})))
    (if (= :instagram (:platform rule))
      (let [post (instagram/fetch-post! url)
            job {:chat-id chat-id :destination-kind :channel :platform :instagram
                 :user-id (:publisher-id rule) :publisher-id (:publisher-id rule)}
            result (send-instagram-post! cfg job post)]
        (when-not (and (= :ok (:status result))
                       (pos-int? (get-in result [:data :message_id]))
                       (seq (get-in result [:data :message_ids])))
          (throw (ex-info "Instagram channel post was not confirmed" {:result result})))
        (subscriptions/record-delivery! post chat-id)
        (get-in result [:data :message_id]))
      (let [job {:chat-id chat-id :message-id 0 :destination-kind :channel
                 :platform :tiktok :user-id (:publisher-id rule)
                 :publisher-id (:publisher-id rule) :url url}
            key (job-key job)
            claimed? (volatile! false)]
        ;; Claim under the ledger lock: two callers cannot both pass the
        ;; duplicate check and race into Telegram with the same video.
        (change-ledger!
         (fn [state]
           (if (or (contains? state key)
                   (already-delivered-tiktok? state job))
             state
             (do
               (vreset! claimed? true)
               (assoc state key (assoc job :status :sending
                                        :sent-at (str (java.time.Instant/now))))))))
        (when @claimed?
          (let [send-started? (volatile! false)]
            (try
              (video/with-video!
               url
               (fn [media]
                 (vreset! send-started? true)
                 (let [res (send-via-bot-api! cfg job media)]
                   (when-not (and (= :ok (:status res))
                                  (pos-int? (get-in res [:data :message_id])))
                     (change-ledger! (fn [state] (assoc-in state [key :status] :unconfirmed)))
                     (throw (ex-info "Channel video send was not confirmed" {:result res})))
                   (record-watched-creator! url)
                   (change-ledger! (fn [state] (assoc-in state [key :status] :sent)))
                   (change-ledger! (fn [state] (assoc-in state [key :sent-id]
                                                          (get-in res [:data :message_id]))))
                   (get-in res [:data :message_id]))))
              (catch Exception e
                (if @send-started?
                  (change-ledger! (fn [state] (assoc-in state [key :status] :unconfirmed)))
                  (change-ledger! (fn [state] (dissoc state key))))
                (throw e)))))))))

(defn- process-job! [cfg job]
  (let [started-send? (volatile! false)]
    (try
      (video/with-media!
       (:url job)
       (fn [media]
         (let [live-cfg (config/load-config)
               rule (some #(when (matching-route? live-cfg % job) %) (active-routes live-cfg))]
           (if-not (and rule (authorized-route? live-cfg rule))
             (finish! job :cancelled {})
             (do
               (finish! job :sending {})
               (vreset! started-send? true)
               (let [{:keys [status data lock-busy?]} (if-let [post (when-not (:path media) (:instagram-post media))]
                                                      (send-instagram-post! live-cfg job post)
                                                      (send! live-cfg job media))
                     delivered? (if (= :channel (:destination-kind job))
                                  (true? (:destination_verified data))
                                  (and (true? (:topic_verified data)) (= (:topic-id job) (:topic_id data))))]
                 (cond
                   (and (= :ok status) (pos-int? (:message_id data)) delivered?)
                   (do (when (= :channel (:destination-kind job))
                         (if (= :instagram (:platform job))
                           (subscriptions/record-delivery! (:instagram-post media) (:chat-id job))
                           (record-watched-creator! (:url job))))
                       (finish! job :sent {:sent-id (:message_id data) :sent-ids (:message_ids data)}))
                   lock-busy? (fail! cfg job :failed :userbot-busy)
                   :else (fail! cfg job :unconfirmed :upload-unconfirmed))))))))
      (catch Exception e
        (if @started-send?
          (fail! cfg job :unconfirmed :upload-unconfirmed)
          (fail! cfg job :failed (or (:reason (ex-data e)) :processing)))))))

(defn drain-one! [cfg]
  (when (seq (active-routes cfg))
    (aio/with-file-lock (state-path "worker.lock")
      (fn []
        (when-let [job (->> (jobs)
                            (filter #(and (#{:sending :queued} (:status %))
                                          (some (fn [rule] (matching-route? cfg rule %))
                                                (active-routes cfg))))
                            (sort-by (juxt :message-id :url)) first)]
          (if (= :sending (:status job))
            (fail! cfg job :unconfirmed :upload-unconfirmed)
            (process-job! cfg job)))))))

(defonce ^:private worker (delay (lane/make-lanes {:max-workers 1 :name-prefix "social-video"})))
(defonce ^:private working? (atom false))


(defn kick! [cfg]
  (when (and (seq (active-routes cfg))
             (compare-and-set! working? false true))
    (lane/submit! @worker :social-video
      (fn []
        (try
          (loop [] (when (drain-one! (config/load-config)) (recur)))
          (catch Exception _
            (binding [*out* *err*] (println "[social-video] Worker paused; check the queue ledger.")))
          (finally (reset! working? false)))))))
