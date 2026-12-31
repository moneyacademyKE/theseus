(ns bb-agent.telegram-social-video-test
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.social-video :as video]
            [bb-agent.instagram-media :as instagram]
            [bb-agent.instagram-subscriptions :as subscriptions]
            [cheshire.core :as json]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-social-video :as social]
            [bb-agent.tiktok-watch :as tiktok-watch]
            [bb-agent.userbot :as userbot]
            [clojure.test :refer [deftest is testing]])
  (:import [java.time Instant]))

(def ^:private route {:chat-id -100123 :topic-id 705 :user-id 33 :since 1234567890})
(def ^:private cfg {:telegram {:allowed-user-ids [33 77]}})
(def ^:private message
  {:chat {:type "supergroup" :id -100123} :is_topic_message true :message_thread_id 705
   :message_id 799 :date 1234567891 :from {:id 33 :is_bot false}
   :text "download https://youtu.be/ThrQd_CHGAg and https://www.youtube.com/watch?v=ThrQd_CHGAg"})
(def ^:private update-1 {:update_id 500 :message message})
(def ^:private two-users (-> route (dissoc :user-id) (assoc :user-ids [33 77] :publisher-id 77)))
(def ^:private second-link "https://vm.tiktok.com/ZSXdLNQ2k/")
(def ^:private update-2
  {:update_id 503 :message (-> message (assoc :message_id 800 :text second-link)
                              (assoc-in [:from :id] 77))})

(defn- in-temp-home [f]
  (let [home (fs/create-temp-dir {:prefix "social-route-test-"})]
    (try
      (with-redefs [config/home (constantly (str home))
                    config/load-config (constantly cfg)]
        (aio/write-private-file! (social/route-path) (pr-str route))
        (f))
      (finally (fs/delete-tree home)))))

(deftest only-owner-original-posts-in-the-pinned-topic-are-picked-up
  (let [selected #(social/jobs-for cfg route %)]
    (is (= [{:chat-id -100123 :topic-id 705 :message-id 799 :user-id 33
             :url "https://www.youtube.com/watch?v=ThrQd_CHGAg"}]
           (selected update-1)))
    (is (= "https://x.com/i/web/status/1234"
           (:url (first (selected {:message (-> message (dissoc :text) (assoc :caption "🎬 Video"
                      :caption_entities [{:type "text_link" :url "https://x.com/i/status/1234"}]))})))))
    (doseq [msg [(assoc message :date (dec (:since route)))
                 (dissoc message :message_id)
                 (assoc message :message_thread_id 706)
                 (assoc message :is_topic_message false)
                 (assoc-in message [:chat :id] -100124)
                 (assoc-in message [:from :id] 77)
                 (assoc-in message [:from :is_bot] true)
                 (assoc message :sender_chat {:id -100123})
                 (assoc message :text "just a chat")]]
      (is (empty? (selected {:message msg}))))
    (is (empty? (selected {:edited_message message})))
    (is (empty? (selected {:channel_post message})))
    (is (empty? (social/jobs-for {} route update-1)))
    (is (empty? (social/jobs-for cfg (dissoc route :since) update-1)))))

(deftest intake-checks-the-topic-allowlist-and-live-operator-status-separately
  (is (= [33 77] (mapv #(-> (social/jobs-for cfg two-users %) first :user-id)
                        [update-1 update-2])))
  (is (= second-link (:url (first (social/jobs-for cfg two-users update-2)))))
  (let [revoked {:telegram {:allowed-user-ids [33 88]}}]
    (is (seq (social/jobs-for revoked two-users update-1)))
    (is (empty? (social/jobs-for revoked two-users update-2)))
    (is (empty? (social/jobs-for revoked two-users (assoc-in update-2 [:message :from :id] 88)))))
  (is (empty? (social/jobs-for cfg (assoc route :user-ids []) update-1))))

(deftest publisher-video-echoes-are-acknowledged-without-dispatch-or-queueing
  (in-temp-home
   (fn []
     (aio/write-private-file! (social/route-path) (pr-str two-users))
     (let [msg (-> (:message update-2) (dissoc :text)
                   (assoc :message_id 801 :caption second-link))
           native {:update_id 504 :message (assoc msg :video {:file_id "native"})}
           document {:update_id 505 :message (assoc msg :message_id 802
                                                   :document {:mime_type "video/mp4"})}]
       (is (empty? (social/jobs-for cfg two-users native)))
       (is (= [[] [native document update-2]]
              (social/partition-updates! cfg [native document update-2])))
       (is (= [800] (mapv :message-id (social/jobs))))))))

(deftest instagram-channel-accepts-link-posts-but-never-reprocesses-upload-captions
  (in-temp-home
   (fn []
     (let [chat-id -100456
           channel-rule {:chat-id chat-id :destination-kind :channel :platform :instagram
                         :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           tiktok-chat -100457
           legacy-rule (-> channel-rule (dissoc :platform) (assoc :chat-id tiktok-chat))
           link "https://www.instagram.com/reel/DhEG83BxN5d/"
           tiktok-link "https://www.tiktok.com/@creator_one/video/7400000000000000001"
           base {:chat {:id chat-id :type "channel"}
                 :sender_chat {:id chat-id :type "channel"}
                 :date 1234567891}
           post (fn [id fields]
                  {:update_id id :channel_post (merge base {:message_id id} fields)})
           request (post 601 {:text link})
           entity-request (post 602 {:text "Reel" :entities [{:type "text_link" :url link}]})
           echoes [(post 603 {:caption link :video {:file_id "native"}})
                   (post 604 {:photo [{:file_id "photo"}]
                              :caption_entities [{:type "text_link" :url link}]})
                   (post 605 {:caption link :document {:mime_type "video/mp4"}})
                   (post 606 {:caption link :media_group_id "album-1"
                              :video {:file_id "album-video"}})
                   (post 607 {:media_group_id "album-1" :photo [{:file_id "album-photo"}]})]
           unaffected [(post 608 {:text "ordinary post"})
                       (post 609 {:text tiktok-link})
                       (update-in (post 610 {:caption link :video {:file_id "foreign"}})
                                  [:channel_post :sender_chat :id] dec)
                       (assoc-in (post 611 {:caption link :video {:file_id "old"}})
                                 [:channel_post :date] 1234567889)]
           legacy-request (-> (post 612 {:text tiktok-link})
                              (assoc-in [:channel_post :chat :id] tiktok-chat)
                              (assoc-in [:channel_post :sender_chat :id] tiktok-chat))]
       (aio/write-private-file! (social/instagram-channel-route-path) (pr-str channel-rule))
       (aio/write-private-file! (social/channel-route-path) (pr-str legacy-rule))
       (doseq [echo echoes]
         (is (empty? (social/jobs-for cfg (social/instagram-channel-route cfg) echo))))
       (let [requests [request entity-request legacy-request]
             updates (into (into requests echoes) unaffected)]
         (is (= [unaffected (into requests echoes)]
                (social/partition-updates! cfg updates)))
         (is (= {601 link 602 link 612 tiktok-link}
                (into {} (map (juxt :message-id :url)) (social/jobs)))))))))

(deftest migration-preserves-queued-work-and-revocation-is-checked-again-before-upload
  (in-temp-home
   (fn []
     (let [state (atom cfg)
           revoke {:telegram {:allowed-user-ids [33]}}
           sends (atom [])]
       (with-redefs [config/load-config #(deref state)
                     video/with-video! (fn [url sink]
                                         (when (= url second-link) (reset! state revoke))
                                         (sink {:path "/tmp/video.mp4"}))
                     userbot/run-userbot-tool (fn [args _]
                                               (swap! sends conj (:chat args))
                                               {:status :ok :data {:message_id 812 :topic_verified true :topic_id 705}})]
         (social/partition-updates! cfg [update-1])
         (aio/write-private-file! (social/route-path) (pr-str two-users))
         (social/partition-updates! cfg [update-1 update-2])
         (is (= :sent (:status (social/drain-one! cfg))))
         (is (nil? (social/drain-one! revoke)))
         (is (= :cancelled (:status (social/drain-one! cfg))))
         (social/partition-updates! cfg [update-1 update-2])
         (is (nil? (social/drain-one! cfg)))
         (is (= [-100123] @sends)))))))

(deftest dispatch-is-durable-before-consumption-and-redeliveries-are-no-ops
  (in-temp-home
   (fn []
     (let [sends (atom [])
           fetches (atom [])
           notice (atom [])
           duplicate (assoc update-1 :update_id 501)
           other {:update_id 502 :message (assoc message :text "no link")}]
       (with-redefs [video/with-video! (fn [url sink]
                                       (swap! fetches conj url)
                                       (sink {:path "/tmp/video.mp4" :width 1920 :height 1080
                                              :duration 5.3 :fps 60 :audio-codec "aac" :title "Workout"}))
                     userbot/run-userbot-tool (fn [args op]
                                               (swap! sends conj [args op])
                                               {:status :ok :data {:message_id 812 :topic_verified true :topic_id 705}})
                     social/notify-failure! (fn [& xs] (swap! notice conj xs))]
         (is (= [[other] [update-1 duplicate]] (social/partition-updates! cfg [update-1 other duplicate])))
         (is (empty? @fetches))
         (is (= :sent (:status (social/drain-one! cfg))))
         (is (= ["https://www.youtube.com/watch?v=ThrQd_CHGAg"] @fetches))
         (is (= 1 (count @sends)))
         (let [[[args op]] @sends]
           (is (= {:action "upload-video" :chat -100123 :topic_id 705 :file_path "/tmp/video.mp4"
                   :width 1920 :height 1080 :duration 5.3}
                  (dissoc args :caption)))
           (is (= "Workout · 1080p60" (:caption args)))
           (is (true? (:userbot/operator-approved? op))))
         (social/partition-updates! cfg [update-1 duplicate])
         (is (nil? (social/drain-one! cfg)))
         (is (= 1 (count @sends)))
         (is (empty? @notice)))))))

(deftest ambiguous-send-is-not-retried-even-after-worker-interruption
  (in-temp-home
   (fn []
     (let [sends (atom 0)
           notices (atom [])]
       (with-redefs [video/with-video! (fn [_ sink] (sink {:path "video.mp4"}))
                     social/notify-failure! (fn [_ job] (swap! notices conj (:reason job)))
                     userbot/run-userbot-tool (fn [& _]
                                               (swap! sends inc)
                                               (throw (AssertionError. "simulated process death after Telegram received the send")))]
         (social/partition-updates! cfg [update-1])
         (is (thrown? AssertionError (social/drain-one! cfg)))
         (is (= :sending (:status (first (social/jobs)))))
         (is (= :unconfirmed (:status (social/drain-one! cfg))))
         (is (= [:upload-unconfirmed] @notices))
         (social/partition-updates! cfg [update-1])
         (is (nil? (social/drain-one! cfg)))
         (is (= 1 @sends)))))))

(deftest legacy-tiktok-queue-finishes-under-its-original-key
  (in-temp-home
   (fn []
     (let [url "https://www.tiktok.com/@example/video/7722108129596558606"
           job {:chat-id -100123 :topic-id 705 :message-id 799 :user-id 33 :url url}
           legacy [-100123 799 url]
           duplicate [-100123 800 url]
           canonical [-100123 :tiktok "example" "7722108129596558606"]
           other-url "https://www.tiktok.com/@example/video/7722108129596558607"
           interrupted [-100123 801 other-url]
           ledger (fs/path (config/home) "state/social-video/jobs.edn")
           read-records #(aio/read-edn-safe ledger {})
           attempts (atom 0)]
       (aio/write-private-file! ledger
                                (pr-str {legacy (assoc job :status :queued)
                                         duplicate (assoc job :status :queued :message-id 800)
                                         interrupted (assoc job :status :sending :url other-url :message-id 801)}))
       (with-redefs [video/with-video! (fn [_ sink] (sink {:path "video.mp4"}))
                     social/notify-failure! (fn [& _])
                     userbot/run-userbot-tool (fn [& _]
                                                (swap! attempts inc)
                                                {:status :ok :data {:message_id 812 :topic_verified true :topic_id 705}})]
         (is (= :sent (:status (social/drain-one! cfg))))
         (is (= :cancelled (:status (social/drain-one! cfg))))
         (is (= :unconfirmed (:status (social/drain-one! cfg))))
         (is (nil? (social/drain-one! cfg)))
         (is (= 1 @attempts))
         (let [records (read-records)]
           (is (= 812 (get-in records [legacy :sent-id])))
           (is (= :duplicate (get-in records [duplicate :reason])))
           (is (= :upload-unconfirmed (get-in records [interrupted :reason])))
           (is (not (contains? records canonical)))))))))

(deftest disabling-the-route-or-removing-the-operator-prevents-draining
  (in-temp-home
   (fn []
     (with-redefs [video/with-video! (fn [& _] (throw (AssertionError. "revoked work must not run")))]
       (social/partition-updates! cfg [update-1])
       (is (nil? (social/drain-one! {})))
       (fs/delete (social/route-path))
       (is (nil? (social/drain-one! cfg)))
       (is (= :queued (:status (first (social/jobs)))))))))

(deftest bot-api-fast-path-uploads-small-videos-without-userbot-and-scales-timeout
  (in-temp-home
   (fn []
     (let [tmp-vid (str (fs/create-temp-file {:prefix "sv-small-" :suffix ".mp4"}))
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33 77]}}
           api-calls (atom [])
           userbot-calls (atom 0)]
       (try
         (spit tmp-vid "fake-mp4-bytes")
         (is (= 90000 (userbot/upload-video-timeout-ms tmp-vid))
             "small files get 90s floor instead of 15-minute queue freeze")
         (is (= 180000 (userbot/upload-video-timeout-ms "/nonexistent/file.mp4")))
         (with-redefs [config/load-config (constantly bot-cfg)
                       video/with-video! (fn [_ sink]
                                           (sink {:path tmp-vid :width 1080 :height 1920
                                                  :duration 12.4 :fps 60 :title "Fast Clip"}))
                       delivery/post-api (fn [_ method req routing _]
                                           (swap! api-calls conj [method req routing])
                                           {:attempts 1 :message-id 909})
                       userbot/run-userbot-tool (fn [& _]
                                                  (swap! userbot-calls inc)
                                                  {:status :ok :data {:message_id 910 :topic_verified true :topic_id 705}})]
           (social/partition-updates! bot-cfg [update-1])
           (let [res (social/drain-one! bot-cfg)]
             (is (= :sent (:status res)))
             (is (= 909 (:sent-id res)))
             (is (zero? @userbot-calls) "<= 45MB video with bot token must bypass MTProto userbot")
             (is (= 1 (count @api-calls)))
             (is (= "sendVideo" (ffirst @api-calls)))))
         (finally
           (fs/delete-if-exists tmp-vid)))))))

(deftest broadcast-channel-intake-preserves-ordinary-posts-and-records-watched-creator
  (in-temp-home
   (fn []
     (let [chan-route {:chat-id -1006088420675 :destination-kind :channel
                       :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           ordinary-post {:update_id 601
                          :channel_post {:chat {:id -1006088420675 :type "channel"}
                                         :message_id 10 :date 1234567895 :text "hello channel"}}
           tiktok-post {:update_id 602
                        :channel_post {:chat {:id -1006088420675 :type "channel"}
                                       :message_id 11 :date 1234567896
                                       :text "check https://www.tiktok.com/@creator_one/video/7400000000000000001"}}
           tmp-vid (str (fs/create-temp-file {:prefix "sv-chan-" :suffix ".mp4"}))
           api-calls (atom [])]
       (try
         (spit tmp-vid "fake-mp4")
         (aio/write-private-file! (social/channel-route-path) (pr-str chan-route))
         (with-redefs [config/load-config (constantly bot-cfg)
                       video/with-video! (fn [url sink]
                                           (sink {:path tmp-vid :width 1080 :height 1920
                                                  :duration 8.0 :title "Clip" :resolved-url url}))
                       delivery/post-api (fn [_ method req routing _]
                                           (swap! api-calls conj [method req routing])
                                           {:attempts 1 :message-id 950})]
           (let [[ordinary handled] (social/partition-updates! bot-cfg [ordinary-post tiktok-post])]
             (is (= [ordinary-post] ordinary)
                 "ordinary non-TikTok channel posts must stay in ordinary for normal chat")
             (is (= [tiktok-post] handled)
                 "TikTok channel post is queued for download"))
           (let [res (social/drain-one! bot-cfg)
                 creators (aio/read-edn-safe (social/creators-path) {})
                 seen (aio/read-edn-safe (social/creator-seen-path) {})]
             (is (= :sent (:status res)))
             (is (= 950 (:sent-id res)))
             (is (= "sendVideo" (ffirst @api-calls)))
             (is (contains? creators "creator_one")
                 "downloaded TikTok creator is automatically recorded in creators.edn")
             (is (= ["7400000000000000001"] (get-in seen ["creator_one" :post-ids]))
                 "downloaded video ID is seeded into creator-seen.edn")))
         (finally
           (fs/delete-if-exists tmp-vid)))))))

(deftest direct-channel-tiktok-delivery-records-and-suppresses-the-video-id
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           url "https://www.tiktok.com/@creator_one/video/7400000000000000001?foo=bar"
           rule {:chat-id chat-id :destination-kind :channel
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           tmp-vid (str (fs/create-temp-file {:prefix "sv-direct-" :suffix ".mp4"}))
           sends (atom 0)]
       (try
         (spit tmp-vid "fake-mp4")
         (aio/write-private-file! (social/channel-route-path) (pr-str rule))
         (with-redefs [config/load-config (constantly bot-cfg)
                       video/with-video! (fn [_ sink]
                                           (sink {:path tmp-vid :width 1080 :height 1920
                                                  :duration 8.0 :title "Clip"}))
                       delivery/post-api (fn [_ _ _ _ _]
                                           (swap! sends inc)
                                           {:attempts 1 :message-id 950})]
           (is (= 950 (social/deliver-channel-video! bot-cfg chat-id url)))
           (is (nil? (social/deliver-channel-video! bot-cfg chat-id
                                                  "https://m.tiktok.com/@creator_one/video/7400000000000000001")))
           (is (= 1 @sends) "a duplicate direct request must not upload again")
           (is (= :sent (:status (first (social/jobs)))))
           (is (= ["7400000000000000001"]
                  (get-in (aio/read-edn-safe (social/creator-seen-path) {})
                          ["creator_one" :post-ids]))))
         (finally
           (fs/delete-if-exists tmp-vid)))))))

(deftest duplicate-tiktok-post-in-a-new-telegram-message-is-not-uploaded-again
  (in-temp-home
   (fn []
     (let [url "https://www.tiktok.com/@creator_one/video/7400000000000000001?foo=bar"
           first-job {:chat-id -1006088420675 :message-id 12 :url url}
           second-job {:chat-id -1006088420675 :message-id 13
                       :url "https://m.tiktok.com/@creator_one/video/7400000000000000001"}
           job-key-fn (ns-resolve 'bb-agent.telegram-social-video 'job-key)
           state {(job-key-fn first-job) (assoc first-job :status :sent)}
           duplicate? (ns-resolve 'bb-agent.telegram-social-video 'already-delivered-tiktok?)]
       (is (= (job-key-fn first-job) (job-key-fn second-job)))
       (is (duplicate? state second-job))
       (is (not (duplicate? state (assoc second-job :url "https://m.tiktok.com/@creator_one/video/7400000000000000002"))))))))

(deftest instagram-photos-and-complete-mixed-carousels-use-checked-media-delivery
  (in-temp-home
   (fn []
     (let [rule {:chat-id -100456 :destination-kind :channel :platform :instagram
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           item (fn [i] {:media_type (if (odd? i) "VIDEO" "IMAGE")
                         :media_url (str "https://s.cdninstagram.com/" i ".jpg")})
           photo (assoc (item 0) :caption "Photo")
           album {:media_type "CAROUSEL_ALBUM" :caption "Album"
                  :children {:data (mapv item (range 11))}}
           calls (atom [])
           next-id (atom 900)
           incomplete? (atom false)]
       (aio/write-private-file! (social/instagram-channel-route-path) (pr-str rule))
       (with-redefs [instagram/fetch-post! (fn [url] (if (re-find #"photo" url) photo album))
                     delivery/default-runtime
                     {:transport (fn [_ request]
                                   (let [body (json/parse-string (:body request) true)
                                         items (:media body)
                                         ids (mapv (fn [_] {:message_id (swap! next-id inc)})
                                                   (if items items [body]))]
                                     (swap! calls conj body)
                                     {:status 200 :body (json/generate-string
                                                        {:ok true :result (if items
                                                                           (if @incomplete? (pop ids) ids)
                                                                           (first ids))})}))
                      :sleep-fn (fn [_] (throw (AssertionError. "must not retry ambiguous uploads")))}
                     video/with-video! (fn [& _] (throw (AssertionError. "photos must not reach video extractor")))
                     social/notify-failure! (fn [& _]) ]
         (let [queue! (fn [id url]
                        (social/partition-updates! cfg
                         [{:channel_post {:chat {:id -100456 :type "channel"}
                                          :message_id id :date 1234567891 :text url}}]))]
           (queue! 901 "https://www.instagram.com/p/photo/")
           (is (= :sent (:status (social/drain-one! cfg))))
           (is (string? (:photo (first @calls))))
           (queue! 902 "https://www.instagram.com/p/album/")
           (let [result (social/drain-one! cfg)
                 batches (rest @calls)
                 media (mapcat :media batches)]
             (is (= :sent (:status result)))
             (is (= 11 (count (:sent-ids result))))
             (is (= [9 2] (mapv #(count (:media %)) batches)))
             (is (= (mapv :media_url (get-in album [:children :data])) (mapv :media media)))
             (is (= ["photo" "video"] (mapv :type (take 2 media))))
             (is (= 1 (count (filter :caption media)))))
           (queue! 903 "https://www.instagram.com/p/incomplete/")
           (reset! incomplete? true)
           (is (= :unconfirmed (:status (social/drain-one! cfg))))
           (is (nil? (social/drain-one! cfg)))
           (is (= 4 (count @calls)))))))))

(deftest instagram-reel-subscribes-owner-only-after-confirmed-delivery
  (in-temp-home
   (fn []
     (let [post {:id "321" :media_type "VIDEO" :owner {:id "42" :username "Creator.One"}}
           rule {:chat-id -100456 :destination-kind :channel :platform :instagram
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           receipt (atom nil)
           queue! (fn [id]
                    (social/partition-updates!
                     cfg [{:channel_post {:chat {:id -100456 :type "channel"}
                                          :message_id id :date 1234567891
                                          :text "https://www.instagram.com/reel/example/"}}]))]
       (aio/write-private-file! (social/instagram-channel-route-path) (pr-str rule))
       (with-redefs-fn {#'instagram/fetch-post! (constantly post)
                        #'video/with-video! (fn [_ f] (f {:path "reel.mp4"}))
                        #'social/send! (fn [_ _ _] @receipt)
                        #'social/notify-failure! (fn [& _])}
         (fn []
           (queue! 901)
           (is (= :unconfirmed (:status (social/drain-one! cfg))))
           (is (empty? (subscriptions/creators)))
           (reset! receipt {:status :ok :data {:message_id 905 :destination_verified true}})
           (queue! 902)
           (is (= :sent (:status (social/drain-one! cfg))))
           (is (= {:user-id "42" :chat-id -100456 :seen-ids ["321"]}
                  (select-keys (get (subscriptions/creators) "creator.one")
                               [:user-id :chat-id :seen-ids])))))))))

(deftest channel-claim-persists-phase-progression-and-allows-transient-retry
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           url "https://www.tiktok.com/@creator_one/video/7400000000000000101"
           rule {:chat-id chat-id :destination-kind :channel
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           tmp-vid (str (fs/create-temp-file {:prefix "sv-phase-" :suffix ".mp4"}))
           ledger-path (fs/path (config/home) "state/social-video/jobs.edn")
           phases-observed (atom [])
           fail-once? (atom true)]
       (try
         (spit tmp-vid "fake-mp4")
         (aio/write-private-file! (social/channel-route-path) (pr-str rule))
         (with-redefs [config/load-config (constantly bot-cfg)
                       video/with-video! (fn [_ sink]
                                           (swap! phases-observed conj
                                                  (-> (aio/read-edn-safe ledger-path {}) vals first :phase))
                                           (when @fail-once?
                                             (reset! fail-once? false)
                                             (throw (ex-info "timed out" {:reason :timeout})))
                                           (sink {:path tmp-vid :width 1080 :height 1920 :duration 8.0 :title "Clip"}))
                       delivery/post-api (fn [_ _ _ _ _]
                                           (swap! phases-observed conj
                                                  (-> (aio/read-edn-safe ledger-path {}) vals first :phase))
                                           {:attempts 1 :message-id 951})]
           (let [r1 (social/deliver-channel-video-outcome! bot-cfg chat-id url)]
             (is (= :failed (:outcome r1)))
             (is (= :timeout (:reason r1)))
             (is (= :failed (-> (aio/read-edn-safe ledger-path {}) vals first :status)))
             (is (= :failed (-> (aio/read-edn-safe ledger-path {}) vals first :phase))))
           (let [r2 (social/deliver-channel-video-outcome! bot-cfg chat-id url)]
             (is (= {:outcome :delivered :message-id 951} r2))
             (is (= [:downloading :downloading :uploading] @phases-observed))
             (let [rec (-> (aio/read-edn-safe ledger-path {}) vals first)]
               (is (= :sent (:status rec)))
               (is (= :sent (:phase rec)))
               (is (= 951 (:sent-id rec))))))
         (finally
           (fs/delete-if-exists tmp-vid)))))))

(deftest abandoned-pre-upload-claim-is-taken-over-when-stale-and-skipped-when-fresh
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           url "https://www.tiktok.com/@creator_one/video/7400000000000000102"
           rule {:chat-id chat-id :destination-kind :channel
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           tmp-vid (str (fs/create-temp-file {:prefix "sv-stale-" :suffix ".mp4"}))
           t0 (Instant/parse "2026-12-28T10:00:00Z")
           t-fresh (.plusSeconds t0 30)
           t-stale (.plusSeconds t0 1200)
           kill? (atom true)
           sends (atom 0)]
       (try
         (spit tmp-vid "fake-mp4")
         (aio/write-private-file! (social/channel-route-path) (pr-str rule))
         (with-redefs [config/load-config (constantly bot-cfg)
                       video/with-video! (fn [_ sink]
                                           (when @kill?
                                             (reset! kill? false)
                                             (throw (AssertionError. "simulated SIGKILL mid-download")))
                                           (sink {:path tmp-vid :width 1080 :height 1920 :duration 8.0 :title "Clip"}))
                       delivery/post-api (fn [_ _ _ _ _]
                                           (swap! sends inc)
                                           {:attempts 1 :message-id 960})]
           (is (thrown? AssertionError
                        (social/deliver-channel-video-outcome! bot-cfg chat-id url {:now t0})))
           (is (= :downloading (:phase (first (social/jobs)))))
           (is (= {:outcome :in-flight :reason :downloading}
                  (social/deliver-channel-video-outcome! bot-cfg chat-id url {:now t-fresh})))
           (is (zero? @sends) "fresh downloading claim must not be taken over")
           (is (= {:outcome :delivered :message-id 960}
                  (social/deliver-channel-video-outcome! bot-cfg chat-id url {:now t-stale})))
           (is (= 1 @sends) "stale pre-upload claim is safely taken over and delivered")
           (is (= :sent (:phase (first (social/jobs))))))
         (finally
           (fs/delete-if-exists tmp-vid)))))))

(deftest abandoned-post-upload-and-absent-phase-legacy-claims-expire-without-replay
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           rule {:chat-id chat-id :destination-kind :channel
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           ledger-path (fs/path (config/home) "state/social-video/jobs.edn")
           t0 (Instant/parse "2026-12-23T10:00:00Z")
           t-later (Instant/parse "2026-12-28T10:00:00Z")
           url-uploading "https://www.tiktok.com/@creator_one/video/7400000000000000201"
           url-legacy "https://www.tiktok.com/@creator_one/video/7400000000000000202"
           url-legacy-notime "https://www.tiktok.com/@creator_one/video/7400000000000000203"
           downloads (atom 0)
           sends (atom 0)]
       (aio/write-private-file! (social/channel-route-path) (pr-str rule))
       (aio/write-private-file!
        ledger-path
        (pr-str {[chat-id :tiktok "creator_one" "7400000000000000201"]
                 {:chat-id chat-id :message-id 0 :destination-kind :channel :platform :tiktok
                  :user-id 33 :publisher-id 33 :url url-uploading
                  :status :sending :phase :uploading :claimed-at (str t0) :phase-at (str t0)}
                 [chat-id :tiktok "creator_one" "7400000000000000202"]
                 {:chat-id chat-id :message-id 0 :destination-kind :channel :platform :tiktok
                  :user-id 33 :publisher-id 33 :url url-legacy
                  :status :sending :sent-at (str t0)}
                 [chat-id :tiktok "creator_one" "7400000000000000203"]
                 {:chat-id chat-id :message-id 0 :destination-kind :channel :platform :tiktok
                  :user-id 33 :publisher-id 33 :url url-legacy-notime
                  :status :sending}}))
       (with-redefs [config/load-config (constantly bot-cfg)
                     video/with-video! (fn [& _] (swap! downloads inc))
                     delivery/post-api (fn [& _] (swap! sends inc) {:attempts 1 :message-id 999})]
         (testing "stale :uploading claim expires to :unconfirmed without replay"
           (is (= {:outcome :suppressed :reason :expired-unconfirmed}
                  (social/deliver-channel-video-outcome! bot-cfg chat-id url-uploading {:now t-later})))
           (is (= :unconfirmed
                  (get-in (aio/read-edn-safe ledger-path {})
                          [[chat-id :tiktok "creator_one" "7400000000000000201"] :status]))))
         (testing "absent-phase legacy :sending claim expires to :unconfirmed without replay"
           (is (= {:outcome :suppressed :reason :expired-unconfirmed}
                  (social/deliver-channel-video-outcome! bot-cfg chat-id url-legacy {:now t-later})))
           (is (= :unconfirmed
                  (get-in (aio/read-edn-safe ledger-path {})
                          [[chat-id :tiktok "creator_one" "7400000000000000202"] :status]))))
         (testing "absent-phase legacy :sending claim without timestamp expires via deliver-channel-video! returning nil"
           (is (nil? (social/deliver-channel-video! bot-cfg chat-id url-legacy-notime {:now t-later})))
           (is (= :unconfirmed
                  (get-in (aio/read-edn-safe ledger-path {})
                          [[chat-id :tiktok "creator_one" "7400000000000000203"] :status]))))
         (is (zero? @downloads) "no post-upload or legacy claim may be downloaded again")
         (is (zero? @sends) "no post-upload or legacy claim may be replayed to Telegram"))))))

(deftest tiktok-watch-merges-only-terminal-outcomes-into-seen-ledger
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           mk-post (fn [id] {:id id :url (str "https://www.tiktok.com/@creator_one/video/" id) :timestamp 100})
           posts [(mk-post "7400000000000000304")
                  (mk-post "7400000000000000303")
                  (mk-post "7400000000000000302")
                  (mk-post "7400000000000000301")]]
       (aio/write-private-file! (social/creators-path)
                                (pr-str {"creator_one" {:handle "creator_one"}}))
       (aio/write-private-file! (social/creator-seen-path)
                                (pr-str {"creator_one" {:post-ids ["7400000000000000300"]
                                                        :checked-at "2026-12-28T09:00:00Z"}}))
       (let [res (tiktok-watch/tick!
                  {:chat-id chat-id
                   :max-deliver-per-creator 5
                   :max-deliver-per-tick 5
                   :fetch-fn (constantly posts)
                   :deliver-fn (fn [url]
                                 (cond
                                   (.endsWith ^String url "301") {:outcome :delivered :message-id 901}
                                   (.endsWith ^String url "302") {:outcome :suppressed :reason :expired-unconfirmed}
                                   (.endsWith ^String url "303") nil
                                   (.endsWith ^String url "304") {:outcome :failed :reason :timeout :error "timed out"}))})
             seen (get (aio/read-edn-safe (social/creator-seen-path) {}) "creator_one")
             seen-set (set (:post-ids seen))]
         (is (= 1 (:delivered res)))
         (is (= 1 (:suppressed res)))
         (is (= 1 (:deferred res)))
         (is (= 1 (count (:errors res))))
         (is (contains? seen-set "7400000000000000301") "confirmed delivery is merged")
         (is (contains? seen-set "7400000000000000302") "terminally suppressed post is merged")
         (is (not (contains? seen-set "7400000000000000303")) "nil/non-terminal outcome must NOT be merged")
         (is (not (contains? seen-set "7400000000000000304")) "transient failure must NOT be merged")
         (is (= [901] (mapv :sent-message-id (:last-posts seen)))
             ":last-posts records only confirmed deliveries with non-nil message IDs"))))))

(deftest tiktok-watch-isolates-per-candidate-failures-and-caps-deliveries-per-tick
  (in-temp-home
   (fn []
     (let [mk-post (fn [h id] {:id id :url (str "https://www.tiktok.com/@" h "/video/" id) :timestamp 100})
           by-creator {"creator_a" [(mk-post "creator_a" "7400000000000000403")
                                    (mk-post "creator_a" "7400000000000000402")
                                    (mk-post "creator_a" "7400000000000000401")]
                       "creator_b" [(mk-post "creator_b" "7400000000000000503")
                                    (mk-post "creator_b" "7400000000000000502")
                                    (mk-post "creator_b" "7400000000000000501")]}
           next-id (atom 1000)
           fail-401? (atom true)]
       (aio/write-private-file! (social/creators-path)
                                (pr-str {"creator_a" {:handle "creator_a"}
                                         "creator_b" {:handle "creator_b"}}))
       (aio/write-private-file! (social/creator-seen-path)
                                (pr-str {"creator_a" {:post-ids [] :checked-at "2026-12-28T09:00:00Z"}
                                         "creator_b" {:post-ids [] :checked-at "2026-12-28T09:00:00Z"}}))
       (let [deliver! (fn [url]
                        (when (and @fail-401? (.endsWith ^String url "401"))
                          (reset! fail-401? false)
                          (throw (ex-info "transient network flake" {:reason :network})))
                        {:outcome :delivered :message-id (swap! next-id inc)})
             r1 (tiktok-watch/tick!
                 {:max-deliver-per-creator 3
                  :max-deliver-per-tick 3
                  :fetch-fn #(get by-creator %)
                  :deliver-fn deliver!})
             seen-after-1 (aio/read-edn-safe (social/creator-seen-path) {})]
         (is (= 2 (:delivered r1)) "401 failed, 402 & 403 succeeded within 3-attempt tick cap")
         (is (= 1 (count (:errors r1))) "401 error recorded without aborting 402 & 403")
         (is (= 3 (:deferred r1)) "creator_b's 3 posts are deferred by per-tick cap")
         (is (= #{"7400000000000000402" "7400000000000000403"}
                (set (get-in seen-after-1 ["creator_a" :post-ids]))))
         (is (empty? (get-in seen-after-1 ["creator_b" :post-ids]))
             "deferred posts are NOT merged into creator-seen.edn")
         (let [r2 (tiktok-watch/tick!
                   {:max-deliver-per-creator 3
                    :max-deliver-per-tick 4
                    :fetch-fn #(get by-creator %)
                    :deliver-fn deliver!})]
           (is (= 4 (:delivered r2)) "next tick retries 401 and delivers creator_b's 3 deferred posts")
           (is (empty? (:errors r2)))))))))

(deftest tiktok-watch-aligns-download-budget-to-slot-timeout
  (testing "effective download timeout always fits inside slot timeout"
    (let [dl (tiktok-watch/effective-download-timeout-ms 300000 3 video/download-ms)]
      (is (< dl 300000))
      (is (< (* 3 dl) 300000)))
    (let [dl (tiktok-watch/effective-download-timeout-ms 120000 3 900000)]
      (is (< (* 3 dl) 120000))))
  (in-temp-home
   (fn []
     (let [chat-id -1006088420675
           url "https://www.tiktok.com/@creator_one/video/7400000000000000601"
           rule {:chat-id chat-id :destination-kind :channel
                 :publisher-id 33 :user-id 33 :user-ids [33] :since 1234567890}
           bot-cfg {:telegram {:token "tok" :allowed-user-ids [33]}}
           observed-timeout (atom nil)]
       (aio/write-private-file! (social/channel-route-path) (pr-str rule))
       (aio/write-private-file! (social/creators-path)
                                (pr-str {"creator_one" {:handle "creator_one"}}))
       (aio/write-private-file! (social/creator-seen-path)
                                (pr-str {"creator_one" {:post-ids [] :checked-at "2026-12-28T09:00:00Z"}}))
       (with-redefs [config/load-config (constantly bot-cfg)
                     video/with-video! (fn [_ sink]
                                         (reset! observed-timeout (video/effective-download-ms))
                                         (sink {:path "clip.mp4" :width 1080 :height 1920 :duration 5.0}))
                     delivery/post-api (fn [_ _ _ _ _] {:attempts 1 :message-id 970})]
         (let [res (tiktok-watch/tick!
                    {:chat-id chat-id
                     :slot-timeout-ms 300000
                     :max-deliver-per-tick 3
                     :fetch-fn (constantly [{:id "7400000000000000601" :url url :timestamp 100}])})]
           (is (= 1 (:delivered res)))
           (is (= (:download-timeout-ms res) @observed-timeout))
           (is (< @observed-timeout (:slot-timeout-ms res)))
           (is (< @observed-timeout video/download-ms))))))))

(deftest instagram-embed-distinguishes-removed-posts-from-undecodable-shells
  (testing "a page Instagram marks EmbedBrokenMedia is :unavailable, never retryable :no-media"
    (is (= :unavailable
           (try (instagram/parse-post-embed-html
                  "<html><body>EmbedBrokenMedia</body></html>" "DhBPiDeR4tX")
                nil
                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
  (testing "a payload-less shell we cannot decode stays :no-media"
    (is (= :no-media
           (try (instagram/parse-post-embed-html "<html><body>no payload here</body></html>" "abc")
                nil
                (catch clojure.lang.ExceptionInfo e (:reason (ex-data e)))))))
  (testing "a real carousel payload still decodes"
    (let [ctx {"gql_data" {"shortcode_media" {"__typename" "GraphSidecar"
                                             "shortcode" "Dg08YPBGDmB"
                                             "id" "123"
                                             "display_url" "https://cdn.example/a.jpg"
                                             "edge_sidecar_to_children"
                                             {"edges" [{"node" {"display_url" "https://cdn.example/1.jpg" "is_video" false}}
                                                       {"node" {"display_url" "https://cdn.example/2.jpg" "is_video" false}}]}}}}
          html (str "<html><body>" (char 34) "contextJSON" (char 34) ":" (json/generate-string (json/generate-string ctx)) "</body></html>")]
      (is (= "CAROUSEL_ALBUM" (:media_type (instagram/parse-post-embed-html html "Dg08YPBGDmB")))))))

(deftest social-video-notices-cover-instagram-no-media
  (is (string? (get @#'social/notices :no-media)))
  (is (not= (get @#'social/notices :no-media) (get @#'social/notices :no-video))))

(deftest instagram-video-url-without-flag-is-not-downgraded-to-image
  (let [v "https://cdn.example/video.mp4"
        p "https://cdn.example/poster.jpg"
        html-for (fn [ctx]
                   (str "<html><body>" (char 34) "contextJSON" (char 34) ":"
                        (json/generate-string (json/generate-string ctx)) "</body></html>"))]
    (testing "single post with video_url but no is_video/GraphVideo flag stays VIDEO"
      (let [ctx {"gql_data" {"shortcode_media" {"__typename" "GraphImage"
                                                 "shortcode" "VIDEO1"
                                                 "id" "1"
                                                 "display_url" p
                                                 "video_url" v}}}
            post (instagram/parse-post-embed-html (html-for ctx) "VIDEO1")]
        (is (= "VIDEO" (:media_type post)))
        (is (= v (:media_url post)))))
    (testing "carousel child with video_url but no flag stays VIDEO, poster IMAGE stays IMAGE"
      (let [ctx {"gql_data" {"shortcode_media" {"__typename" "GraphSidecar"
                                                 "shortcode" "CAR1"
                                                 "id" "2"
                                                 "display_url" p
                                                 "edge_sidecar_to_children"
                                                 {"edges" [{"node" {"id" "3" "display_url" p "is_video" false "video_url" v}}
                                                           {"node" {"id" "4" "display_url" p "is_video" false}}]}}}}
            children (:data (:children (instagram/parse-post-embed-html (html-for ctx) "CAR1")))]
        (is (= ["VIDEO" "IMAGE"] (mapv :media_type children)))
        (is (= [v p] (mapv :media_url children)))))
    (testing "blank video_url never upgrades an image"
      (let [ctx {"gql_data" {"shortcode_media" {"__typename" "GraphImage"
                                                 "shortcode" "IMG1"
                                                 "id" "5"
                                                 "display_url" p
                                                 "video_url" "  "}}}
            post (instagram/parse-post-embed-html (html-for ctx) "IMG1")]
        (is (= "IMAGE" (:media_type post)))
        (is (= p (:media_url post)))))))

(deftest instagram-video-flag-without-url-is-still-a-video-post
  (testing "a post flagged is_video/GraphVideo with no video_url still dispatches as a video"
    (is (true? (instagram/video-post? {:media_type "IMAGE" :video-flag? true}))))
  (testing "a decoded video post is a video post"
    (is (true? (instagram/video-post? {:media_type "VIDEO"}))))
  (testing "a plain image post is not a video post"
    (is (false? (instagram/video-post? {:media_type "IMAGE" :video-flag? false})))))
