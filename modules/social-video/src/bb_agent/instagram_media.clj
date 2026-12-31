(ns bb-agent.instagram-media
  "Shared public Instagram post decoding and ordered Telegram media planning."
  (:require [babashka.http-client :as http]
            [bb-agent.preflight :as preflight]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.time Instant]))

(def ^:private instagram-web-base "https://www.instagram.com")

(def ^:private browser-user-agent
  "A real Safari UA. The embed endpoint answers bot-ish agents with a
   payload-less ~489 KB shell: bare `Mozilla/5.0` never carries contextJSON,
   so every post looks like a missing one."
  (str "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7) AppleWebKit/605.1.15 "
       "(KHTML, like Gecko) Version/17.4 Safari/605.1.15"))

(defn- fail [message data]
  (throw (ex-info message data)))

(defn extract-json-string
  "Linear-scan extraction of a JSON string value immediately following `key-marker`.
   Avoids regex backtracking on large HTML embeds."
  [^String html ^String key-marker]
  (when (and (string? html) (string? key-marker))
    (let [idx (.indexOf html key-marker)]
      (when (nat-int? idx)
        (let [start (+ idx (count key-marker))]
          (loop [i start escaped? false]
            (when (< i (.length html))
              (let [ch (.charAt html i)]
                (cond
                  escaped? (recur (inc i) false)
                  (= ch \\) (recur (inc i) true)
                  (= ch \") (json/parse-string (subs html (dec start) (inc i)))
                  :else (recur (inc i) false))))))))))

(defn- embed-video-url
  "Positive video evidence on an Instagram embed node.

   Instagram omits is_video/GraphVideo on some video posts; a missing flag must
   never downgrade a real video_url to the poster image."
  [node]
  (let [url (:video_url node)]
    (when (and (string? url) (not (str/blank? url)))
      url)))

(defn video-post?
  "True when an Instagram post is a video, even if the embed exposed no video_url.

   Some video posts carry only is_video/GraphVideo plus a poster display_url;
   dispatch must key on the flag, never on a media URL being present."
  [post]
  (or (= "VIDEO" (:media_type post))
      (true? (:video-flag? post))))

(defn- normalize-embed-child [edge]
  (let [node (or (:node edge) edge)
        video-url (embed-video-url node)
        display-url (:display_url node)]
    {:id (str (:id node))
     :media_type (if video-url "VIDEO" "IMAGE")
     :media_url (or video-url display-url)}))

(defn normalize-embed-media [item]
  (let [sm (or (:shortcode_media item) item)
        shortcode (:shortcode sm)
        typename (:__typename sm)
        ts-sec (:taken_at_timestamp sm)
        caption-text (get-in sm [:edge_media_to_caption :edges 0 :node :text])
        video-url (embed-video-url sm)
        display-url (:display_url sm)
        sidecar-edges (get-in sm [:edge_sidecar_to_children :edges])
        base {:id (str (:id sm))
              :owner (when-let [owner (:owner sm)]
                       {:id (some-> (:id owner) str) :username (:username owner)})
              :caption caption-text
              :permalink (when (seq shortcode)
                           (str instagram-web-base "/p/" shortcode "/"))
              :video-flag? (or (= "GraphVideo" typename) (true? (:is_video sm)))
              :timestamp (when (number? ts-sec)
                           (str (Instant/ofEpochSecond (long ts-sec))))}]
    (cond
      (and (= "GraphSidecar" typename) (seq sidecar-edges))
      (assoc base
             :media_type "CAROUSEL_ALBUM"
             :children {:data (mapv normalize-embed-child sidecar-edges)})

      (some? video-url)
      (assoc base :media_type "VIDEO" :media_url video-url)

      :else
      (assoc base :media_type "IMAGE" :media_url display-url))))

(defn- safe-media-url! [url]
  (let [uri (try (URI. ^String url)
                 (catch Exception _
                   (fail "Instagram returned an invalid media URL"
                         {:reason :invalid-media-url})))
        host (some-> (.getHost uri) str/lower-case)]
    (when-not (and (= "https" (.getScheme uri)) host
                   (some #(.endsWith host %) [".cdninstagram.com" ".fbcdn.net"]))
      (fail "Instagram media must come from an official HTTPS media CDN"
            {:reason :untrusted-media-host}))
    url))

(defn- telegram-media [item]
  (let [kind (:media_type item)
        telegram-type (case kind "IMAGE" "photo" "VIDEO" "video"
                            (fail "Instagram contains an unsupported media type"
                                  {:reason :unsupported-media-type :type kind}))
        url (safe-media-url! (:media_url item))]
    (cond-> {:type telegram-type :media url}
      (= "video" telegram-type) (assoc :supports_streaming true))))

(defn- caption [post]
  (let [link (some-> (:permalink post) str str/trim)
        source (some-> (:caption post) str/trim)
        source (if (seq source) source "")
        suffix (if (seq link) (str "\n" link) "")
        room (- 1024 (count suffix))
        text (if (> (count source) room)
               (str (.substring source 0 (.offsetByCodePoints source 0 (max 0 (- room 1)))) "…")
               source)]
    (str text suffix)))

(defn post-batches
  "Build Telegram-compatible, chronological media sends for an Instagram post."
  [post]
  (let [children (get-in post [:children :data])
        items (if (= "CAROUSEL_ALBUM" (:media_type post))
                (do
                  (when-not (and (vector? children) (<= 2 (count children) 20))
                    (fail "Instagram carousel has no supported photo or video items"
                          {:reason :invalid-instagram-carousel}))
                  children)
                [post])
        media (mapv telegram-media items)
        post-caption (caption post)]
    (if (= 1 (count media))
      (mapv (fn [{:keys [type media supports_streaming]}]
              (cond-> {:method (if (= "photo" type) "sendPhoto" "sendVideo")
                       :payload (cond-> {(if (= "photo" type) "photo" "video") media}
                                  supports_streaming (assoc "supports_streaming" true))}
                (seq post-caption) (update :payload assoc "caption" post-caption)))
            media)
      (let [first-batch-size (if (and (> (count media) 10)
                                      (= 1 (mod (count media) 10))) 9 10)]
        (->> media
             (partition-all first-batch-size)
             (map-indexed
              (fn [batch-index batch]
                {:method "sendMediaGroup"
                 :payload
                 {"media"
                  (mapv (fn [index item]
                          (cond-> item
                            (and (zero? batch-index) (zero? index)
                                 (seq post-caption))
                            (assoc :caption post-caption)))
                        (range) batch)}}))
             vec)))))

(defn inspect-post-caption! [post]
  (let [text (caption post)]
    (when (seq text)
      (let [tmp (java.io.File/createTempFile "ig-caption-" ".txt")]
        (try
          (spit tmp text)
          (preflight/inspect-outbound! (.getPath tmp) {:instagram-watch/caption? true})
          (finally
            (.delete tmp)))))))

(defn parse-post-embed-html
  "Decode one complete public post, never replacing a carousel video with its poster.

   A post Instagram itself declares gone (its EmbedBrokenMedia page) is reported as
   :unavailable and must never be retried; a response we merely could not decode
   stays :no-media. Collapsing the two hides removed posts behind a retry loop."
  [html shortcode]
  (let [html (str html)
        removed? (str/includes? html "EmbedBrokenMedia")
        ctx (try
              (some-> (extract-json-string html "\"contextJSON\":\"")
                      (json/parse-string true))
              (catch Exception _
                (fail "Instagram returned unreadable post metadata." {:reason :no-media})))
        source (get-in ctx [:gql_data :shortcode_media])
        children (get-in source [:edge_sidecar_to_children :edges])
        video? (some? (embed-video-url source))]
    (when-not (and (map? source) (= shortcode (:shortcode source)))
      (fail (if removed?
              "Instagram says this post was removed or its link is broken."
              "Instagram returned a page without the post payload.")
            {:reason (if removed? :unavailable :no-media)}))
    (when (= "GraphSidecar" (:__typename source))
      (when-not (and (vector? children) (<= 2 (count children) 20))
        (fail "Instagram did not expose the complete carousel." {:reason :no-media}))
      (doseq [edge children
              :let [node (:node edge)]
              :when (or (:is_video node) (= "GraphVideo" (:__typename node)))]
        (when-not (and (string? (:video_url node)) (not (str/blank? (:video_url node))))
          (fail "Instagram did not expose a playable video in this carousel." {:reason :no-media}))))
    (cond-> (normalize-embed-media source)
      video? (assoc :media_type "VIDEO"))))

(defn fetch-post-with-request!
  "Read one public post through an injectable HTTP getter; no login."
  [request-fn url]
  (let [[_ shortcode] (re-matches #"https://www\.instagram\.com/(?:p|reel|tv)/([\w-]+)/" url)]
    (when-not shortcode (fail "Unsupported Instagram post link." {:reason :unsupported}))
    (let [response (try
                     (request-fn (str "https://www.instagram.com/p/" shortcode "/embed/captioned/")
                               {:timeout 15000 :throw false
                                :headers {"user-agent" browser-user-agent
                                         "accept-language" "en-US,en;q=0.9"}})
                     (catch Exception _
                       (fail "Instagram could not be reached." {:reason :network})))
          status (:status response)]
      (when-not (and (integer? status) (<= 200 status 299) (string? (:body response)))
        (fail "Instagram did not make this post publicly accessible." {:reason :unavailable}))
      (parse-post-embed-html (:body response) shortcode))))

(defn fetch-post!
  "Read public post metadata from the fixed Instagram embed endpoint; no login."
  [url]
  (fetch-post-with-request! http/get url))
