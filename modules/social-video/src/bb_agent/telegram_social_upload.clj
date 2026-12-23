(ns bb-agent.telegram-social-upload
  "Telegram upload transports and delivery receipts for social video."
  (:require [babashka.fs :as fs]
            [bb-agent.instagram-media :as instagram]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.userbot :as userbot]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defn- label [{:keys [title width height fps]}]
  (let [title (str/trim (str/replace (or title "Video") #"[\p{Cntrl}\s]+" " "))
        title (if (str/blank? title) "Video" title)
        res (when (and width height) (str (min width height) "p"))]
    (str (subs title 0 (min 180 (count title)))
         (when res (str " · " res (when (and fps (>= fps 48)) (Math/round (double fps))))))))

(def ^:private bot-api-video-max-bytes (* 45 1024 1024))

(defn send-via-bot-api!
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

(defn send-instagram-post! [cfg job post]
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

(defn send-video! [cfg job {:keys [path width height duration] :as media}]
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
