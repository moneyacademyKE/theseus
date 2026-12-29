(ns bb-agent.telegram-social-video
  "Opt-in, operator-scoped social media intake and an at-most-once send boundary."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session-lane :as lane]
            [bb-agent.social-video :as video]
            [bb-agent.social-video-claim :as claim]
            [bb-agent.instagram-media :as instagram]
            [bb-agent.telegram-social-upload :as upload]
            [bb-agent.instagram-subscriptions :as subscriptions]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-guard :as guard]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- state-path [name] (str (fs/path (config/home) "state" "social-video" name)))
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
(defn- route [] (some-> (aio/read-edn-safe (route-path) nil) target-route))
(defn- channel-route [cfg] (channel-route-for cfg (channel-route-path)))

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

(defn- request-key [{:keys [chat-id message-id url]}]
  [chat-id message-id url])

(defn- job-key [{:keys [chat-id url] :as job}]
  (if-let [{:keys [handle id]} (parse-tiktok-video-url url)]
    [chat-id :tiktok handle id]
    (request-key job)))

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
   :no-media "Instagram returned no media for that post — usually deleted, private, or region-locked."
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

(defn- finish! [entry-key job status extra]
  (let [record (merge job {:status status} extra)]
    (change-ledger! #(assoc % entry-key record))
    record))

(defn- fail! [cfg entry-key job status reason]
  (let [record (finish! entry-key job status {:reason reason})]
    (binding [*out* *err*] (println "[social-video]" (:message-id job) (name reason)))
    (notify-failure! cfg record)
    record))

(defn- send! [cfg job media]
  (upload/send-video! cfg job media))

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

(defn- deliver-tiktok-channel! [cfg rule url opts]
  (let [job {:chat-id (:chat-id rule) :message-id 0 :destination-kind :channel
             :platform :tiktok :user-id (:publisher-id rule)
             :publisher-id (:publisher-id rule) :url url}
        key (job-key job)
        now-fn (claim/resolve-now-fn opts)
        stale-ms (or (:claim-stale-ms opts) (claim/stale-ms-for-timeout (:timeout-ms opts)))
        decision* (volatile! nil)]
    (change-ledger!
     (fn [state]
       (let [d (claim/evaluate-claim
                {:existing (get state key)
                 :already-delivered-elsewhere? (already-delivered-tiktok? (dissoc state key) job)
                 :job job :now-instant (now-fn) :stale-ms stale-ms})]
         (vreset! decision* d)
         (if (#{:claim :expire} (:action d)) (assoc state key (:entry d)) state))))
    (if (not= :claim (:action @decision*))
      (:outcome @decision*)
      (let [send-started? (volatile! false)]
        (try
          (binding [video/*download-timeout-ms* (or (:timeout-ms opts) video/*download-timeout-ms*)]
            (video/with-video!
             url
             (fn [media]
               (change-ledger! #(update % key claim/mark-uploading (str (now-fn))))
               (vreset! send-started? true)
               (let [res (upload/send-via-bot-api! cfg job media)
                     msg-id (get-in res [:data :message_id])]
                 (when-not (and (= :ok (:status res)) (pos-int? msg-id))
                   (change-ledger! #(update % key claim/mark-unconfirmed (str (now-fn))))
                   (throw (ex-info "Channel video send was not confirmed"
                                   {:reason :upload-unconfirmed :result res})))
                 (record-watched-creator! url)
                 (change-ledger! #(update % key claim/mark-sent msg-id (str (now-fn))))
                 {:outcome :delivered :message-id msg-id}))))
          (catch Exception e
            (let [{:keys [update-fn outcome]} (claim/exception-outcome @send-started? e (str (now-fn)))]
              (change-ledger! #(update % key update-fn))
              outcome)))))))

(defn deliver-channel-video-outcome!
  "Download and upload a supported channel post once per TikTok video ID.
   Returns {:outcome :delivered|:suppressed|:in-flight|:failed ...}."
  ([cfg chat-id url] (deliver-channel-video-outcome! cfg chat-id url {}))
  ([cfg chat-id url opts]
   (let [url (first (video/links url))
         rule (some #(when (and (= :channel (:destination-kind %)) (= chat-id (:chat-id %))) %)
                    (active-routes cfg))]
     (when-not (and rule url (accepts-url? rule url))
       (throw (ex-info "No authorized channel route for this post" {:chat-id chat-id})))
     (if (= :instagram (:platform rule))
       (let [post (instagram/fetch-post! url)
             job {:chat-id chat-id :destination-kind :channel :platform :instagram
                  :user-id (:publisher-id rule) :publisher-id (:publisher-id rule)}
             result (upload/send-instagram-post! cfg job post)]
         (when-not (and (= :ok (:status result))
                        (pos-int? (get-in result [:data :message_id]))
                        (seq (get-in result [:data :message_ids])))
           (throw (ex-info "Instagram channel post was not confirmed" {:result result})))
         (subscriptions/record-delivery! post chat-id)
         {:outcome :delivered :message-id (get-in result [:data :message_id])})
       (deliver-tiktok-channel! cfg rule url opts)))))

(defn deliver-channel-video!
  "Download and upload a supported channel post once per TikTok video ID."
  ([cfg chat-id url] (deliver-channel-video! cfg chat-id url {}))
  ([cfg chat-id url opts]
   (let [{:keys [outcome message-id exception]} (deliver-channel-video-outcome! cfg chat-id url opts)]
     (cond
       (= :delivered outcome) message-id
       exception (throw exception)
       :else nil))))

(defn- process-job! [cfg entry-key job]
  (let [started-send? (volatile! false)]
    (try
      (video/with-media!
       (:url job)
       (fn [media]
         (let [live-cfg (config/load-config)
               rule (some #(when (matching-route? live-cfg % job) %) (active-routes live-cfg))]
           (if-not (and rule (authorized-route? live-cfg rule))
             (finish! entry-key job :cancelled {})
             (do
               (finish! entry-key job :sending {:phase :uploading :phase-at (str (java.time.Instant/now))})
               (vreset! started-send? true)
               (let [{:keys [status data lock-busy?]} (if-let [post (when-not (:path media) (:instagram-post media))]
                                                      (upload/send-instagram-post! live-cfg job post)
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
                       (finish! entry-key job :sent {:phase :sent :sent-id (:message_id data) :sent-ids (:message_ids data)}))
                   lock-busy? (fail! cfg entry-key job :failed :userbot-busy)
                   :else (fail! cfg entry-key job :unconfirmed :upload-unconfirmed))))))))
      (catch Exception e
        (if @started-send?
          (fail! cfg entry-key job :unconfirmed :upload-unconfirmed)
          (fail! cfg entry-key job :failed (or (:reason (ex-data e)) :processing)))))))

(defn drain-one! [cfg]
  (when-let [routes (seq (active-routes cfg))]
    (aio/with-file-lock (state-path "worker.lock")
      (fn []
        (let [ledger (read-ledger)]
          (when-let [[entry-key job] (->> ledger
                                         (filter (fn [[_ job]]
                                                   (and (#{:sending :queued} (:status job))
                                                        (not= 0 (:message-id job))
                                                        (some #(matching-route? cfg % job) routes))))
                                         (sort-by (fn [[k job]] [(:message-id job) (:url job) (pr-str k)]))
                                         first)]
            (cond
              (= :sending (:status job))
              (fail! cfg entry-key job :unconfirmed :upload-unconfirmed)

              (already-delivered-tiktok?
               (into {} (remove (fn [[_ j]] (= :queued (:status j)))) ledger) job)
              (finish! entry-key job :cancelled {:reason :duplicate})

              :else (process-job! cfg entry-key job))))))))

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
