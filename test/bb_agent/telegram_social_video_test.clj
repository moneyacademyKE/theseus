(ns bb-agent.telegram-social-video-test
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.social-video :as video]
            [bb-agent.telegram-social-video :as social]
            [bb-agent.userbot :as userbot]
            [clojure.test :refer [deftest is]]))

(def ^:private route {:chat-id -100123 :topic-id 705 :user-id 33 :since 1234567890})
(def ^:private cfg {:telegram {:allowed-user-ids [33 77]}})
(def ^:private message
  {:chat {:type "supergroup" :id -100123} :is_topic_message true :message_thread_id 705
   :message_id 799 :date 1234567891 :from {:id 33 :is_bot false}
   :text "download https://youtu.be/ThrQd_CHGAg and https://www.youtube.com/watch?v=ThrQd_CHGAg"})
(def ^:private update-1 {:update_id 500 :message message})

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

(deftest disabling-the-route-or-removing-the-operator-prevents-draining
  (in-temp-home
   (fn []
     (with-redefs [video/with-video! (fn [& _] (throw (AssertionError. "revoked work must not run")))]
       (social/partition-updates! cfg [update-1])
       (is (nil? (social/drain-one! {})))
       (fs/delete (social/route-path))
       (is (nil? (social/drain-one! cfg)))
       (is (= :queued (:status (first (social/jobs)))))))))
