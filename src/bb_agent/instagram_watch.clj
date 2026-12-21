(ns bb-agent.instagram-watch
  "Opt-in, polling Instagram feed mirror for an authorized professional account."
  (:require [babashka.http-client :as http]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.preflight :as preflight]
            [bb-agent.telegram-delivery :as telegram]
            [cheshire.core :as json]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.set :as set]
            [clojure.string :as str])
  (:import [java.net URI]
           [java.nio.file Files Path]
           [java.nio.file.attribute PosixFilePermission]
           [java.time Instant OffsetDateTime]
           [java.time.format DateTimeParseException]))

(def expected-username "rcnairobisouth")
(def media-fields
  "id,caption,media_type,media_url,permalink,timestamp,thumbnail_url,children{id,media_type,media_url,thumbnail_url}")
(def instagram-base "https://graph.instagram.com")
(def instagram-web-base "https://www.instagram.com")
(def max-pages 10)
(def max-seen-ids 1000)

(defn settings-path
  "Return the private, user-specific Instagram credential file beside config.edn."
  []
  (str (.resolve (.getParent ^Path (config/config-file)) "instagram-watch.edn")))

(defn state-path
  "Return the non-repository path that stores delivered IDs and the subscription watermark."
  []
  (str (io/file (config/home) "state" "instagram-watch" "state.edn")))

(defn- fail [message data]
  (throw (ex-info message data)))

(declare validate-settings!)

(defn- offset-instant [timestamp]
  (when-not (string? timestamp)
    (fail "Instagram media has no valid timestamp" {:reason :missing-timestamp}))
  (try
    (Instant/parse (str/replace timestamp #"([+-]\d\d)(\d\d)$" "$1:$2"))
    (catch DateTimeParseException _
      (try
        (.toInstant (OffsetDateTime/parse
                     (str/replace timestamp #"([+-]\d\d)(\d\d)$" "$1:$2")))
        (catch DateTimeParseException _
          (fail "Instagram returned an unsupported media timestamp"
                {:reason :invalid-timestamp}))))))

(defn- timestamp [media]
  (offset-instant (:timestamp media)))

(defn- authorized-destination! [telegram-config route]
  (let [chat-id (:chat-id route)
        publisher-id (:publisher-id route)
        allowed (set (get-in telegram-config [:telegram :allowed-user-ids]))]
    (when-not (and (get-in telegram-config [:telegram :token])
                   (= :channel (:destination-kind route))
                   (integer? chat-id) (neg? chat-id)
                   (pos-int? publisher-id) (contains? allowed publisher-id))
      (fail "No authorized Instagram delivery channel is configured"
            {:reason :unconfigured-channel}))
    chat-id))

(defn- private-settings! [path]
  (let [f (io/file path)]
    (when-not (.isFile f)
      (fail "Instagram watch credentials are not configured"
            {:reason :missing-credentials :path path}))
    (try
      (let [permissions (Files/getPosixFilePermissions (.toPath f)
                                                       (make-array java.nio.file.LinkOption 0))
            exposed (set [PosixFilePermission/GROUP_READ
                          PosixFilePermission/GROUP_WRITE
                          PosixFilePermission/GROUP_EXECUTE
                          PosixFilePermission/OTHERS_READ
                          PosixFilePermission/OTHERS_WRITE
                          PosixFilePermission/OTHERS_EXECUTE])]
        (when (seq (clojure.set/intersection permissions exposed))
          (fail "Instagram credentials must be private to the account owner"
                {:reason :insecure-credentials-permissions :path path})))
      (catch UnsupportedOperationException _ nil))
    (let [settings (try
                     (edn/read-string (slurp f))
                     (catch Exception _
                       (fail "Instagram credential file is not valid EDN"
                             {:reason :invalid-credentials})))]
      (validate-settings! settings))))

(defn validate-settings!
  "Validate Instagram watch settings for either :public-embed (zero-login) or :graph-api."
  [{:keys [mode access-token expected-username] :as settings}]
  (let [username (some-> expected-username str/trim (str/replace-first "^@" "") str/lower-case)
        resolved-mode (or mode (if (and (string? access-token) (not (str/blank? access-token)))
                                 :graph-api
                                 :public-embed))]
    (when-not (and (map? settings)
                   (contains? #{:graph-api :public-embed} resolved-mode)
                   (string? username) (not (str/blank? username))
                   (or (= :public-embed resolved-mode)
                       (and (string? access-token) (not (str/blank? access-token)))))
      (fail "Instagram watch settings are invalid"
            {:reason :invalid-credentials :mode resolved-mode}))
    (assoc settings :mode resolved-mode :expected-username username)))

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

(defn- normalize-embed-child [edge]
  (let [node (or (:node edge) edge)
        video-url (:video_url node)
        display-url (:display_url node)]
    {:id (str (:id node))
     :media_type (if (and (:is_video node) (string? video-url) (not (str/blank? video-url)))
                   "VIDEO"
                   "IMAGE")
     :media_url (or (when (and (:is_video node) (string? video-url) (not (str/blank? video-url)))
                      video-url)
                    display-url)}))

(defn- normalize-embed-media [item]
  (let [sm (or (:shortcode_media item) item)
        shortcode (:shortcode sm)
        typename (:__typename sm)
        ts-sec (:taken_at_timestamp sm)
        caption-text (get-in sm [:edge_media_to_caption :edges 0 :node :text])
        video-url (:video_url sm)
        display-url (:display_url sm)
        sidecar-edges (get-in sm [:edge_sidecar_to_children :edges])
        base {:id (str (:id sm))
              :caption caption-text
              :permalink (when (seq shortcode)
                           (str instagram-web-base "/p/" shortcode "/"))
              :timestamp (when (number? ts-sec)
                           (str (Instant/ofEpochSecond (long ts-sec))))}]
    (cond
      (and (= "GraphSidecar" typename) (seq sidecar-edges))
      (assoc base
             :media_type "CAROUSEL_ALBUM"
             :children {:data (mapv normalize-embed-child sidecar-edges)})

      (and (or (= "GraphVideo" typename) (:is_video sm))
           (string? video-url) (not (str/blank? video-url)))
      (assoc base :media_type "VIDEO" :media_url video-url)

      :else
      (assoc base :media_type "IMAGE" :media_url display-url))))

(defn parse-public-embed-html
  "Parse Instagram's public /{username}/embed/ HTML into {:account ... :posts [...]}."
  [html expected-user]
  (let [raw (extract-json-string html "\"contextJSON\":\"")
        ctx (when (string? raw)
              (try (json/parse-string raw true)
                   (catch Exception _ nil)))
        profile (:context ctx)
        username (some-> (:username profile) str/lower-case)
        user-id (some-> (or (:id profile)
                            (get-in profile [:graphql_media 0 :shortcode_media :owner :id])
                            username)
                        str)
        raw-media (:graphql_media profile)]
    (when-not (and (map? profile) (string? username) (vector? raw-media))
      (fail "Instagram public embed did not contain readable profile media"
            {:reason :instagram-embed-parse-error}))
    (when-not (= expected-user username)
      (fail "Instagram public embed username did not match subscription"
            {:reason :instagram-account-mismatch :expected expected-user :actual username}))
    {:account {:user-id user-id :username username}
     :posts (mapv normalize-embed-media raw-media)}))

(defn- fetch-public-embed! [request-fn username]
  (let [response
        (try
          (request-fn {:uri (str instagram-web-base "/" username "/embed/")
                       :method :get
                       :headers {"Accept" "text/html,application/xhtml+xml"
                                 "User-Agent" "Mozilla/5.0 (Macintosh; Intel Mac OS X 10_15_7)"}
                       :timeout 15000
                       :throw false})
          (catch Exception _
            (fail "Instagram public embed request failed"
                  {:reason :instagram-transport-error})))
        status (:status response)
        body (if (string? (:body response))
               (:body response)
               (when (:body response) (slurp (:body response))))]
    (when-not (and (integer? status) (<= 200 status 299) (string? body))
      (fail "Instagram public embed returned a non-2xx response"
            {:reason :instagram-embed-http-error :status status}))
    (parse-public-embed-html body username)))

(defn- request-json! [request-fn access-token path params]
  (let [response
        (try
          (request-fn {:uri (str instagram-base path)
                       :method :get
                       :headers {"Authorization" (str "Bearer " access-token)
                                 "Accept" "application/json"}
                       :query-params params
                       :timeout 15000
                       :throw false})
          (catch Exception _
            (fail "Instagram API request failed" {:reason :instagram-transport-error})))
        status (:status response)
        payload (try
                  (json/parse-string (if (string? (:body response))
                                       (:body response)
                                       (slurp (:body response))) true)
                  (catch Exception _
                    (fail "Instagram API returned an unreadable response"
                          {:reason :invalid-instagram-response :status status})))]
    (when-not (and (integer? status) (<= 200 status 299) (map? payload))
      (fail "Instagram API request was unsuccessful"
            {:reason :instagram-api-error
             :status status
             :code (get-in payload [:error :code])
             :type (get-in payload [:error :type])}))
    payload))

(defn- account! [request-fn access-token]
  (let [account (request-json! request-fn access-token "/me"
                               {"fields" "user_id,username"})
        username (some-> (:username account) str/lower-case)]
    (when-not (and (or (string? (:user_id account))
                       (integer? (:user_id account)))
                   (= expected-username username))
      (fail "Instagram token does not belong to the subscribed Rotary account"
            {:reason :instagram-account-mismatch}))
    {:user-id (str (:user_id account)) :username username}))

(defn- fetch-page [request-fn access-token user-id cursor]
  (request-json!
   request-fn access-token (str "/" user-id "/media")
   (cond-> {"fields" media-fields "limit" "100"}
     (seq cursor) (assoc "after" cursor))))

(defn- read-state [path]
  (if-not (.isFile (io/file path))
    nil
    (try
      (let [state (edn/read-string (slurp path))]
        (when-not (and (map? state) (= 1 (:version state))
                       (vector? (:seen-ids state))
                       (or (nil? (:pending-batches state))
                           (map? (:pending-batches state))))
          (fail "Instagram watch state has an unsupported format"
                {:reason :invalid-state}))
        state)
      (catch clojure.lang.ExceptionInfo e (throw e))
      (catch Exception _
        (fail "Instagram watch state cannot be read safely" {:reason :invalid-state})))))

(defn- save-state! [path state]
  (io/make-parents (io/file path))
  (aio/write-private-file! path (pr-str state))
  state)

(defn- same-account! [state account]
  (when (and state
             (or (not= (:user-id account) (:instagram-user-id state))
                 (not= (:username account) (:username state))))
    (fail "Instagram credentials no longer match the saved subscription"
          {:reason :instagram-account-changed})))

(defn- media-in-feed! [data]
  (when-not (and (vector? data) (every? #(and (map? %) (string? (:id %))) data))
    (fail "Instagram returned an invalid media list" {:reason :invalid-media-list}))
  data)

(defn- new-posts-on-page [page boundary]
  (loop [[media & more] (media-in-feed! (:data page)) found []]
    (if-not media
      {:posts found :stopped? false}
      (let [post-time (timestamp media)]
        (if (or (contains? (:seen-ids boundary) (:id media))
                (and (:watermark boundary)
                     (.isBefore post-time ^Instant (:watermark boundary))))
          {:posts found :stopped? true}
          (recur more (conj found media)))))))

(defn- posts-since [request-fn access-token account boundary]
  (loop [cursor nil seen-cursors #{} page-count 0 found-posts []]
    (when (>= page-count max-pages)
      (fail "Instagram feed exceeds the safe polling page limit"
            {:reason :instagram-page-limit :page-limit max-pages}))
    (let [page (fetch-page request-fn access-token (:user-id account) cursor)
          {:keys [posts stopped?]} (new-posts-on-page page boundary)
          all-posts (into found-posts posts)
          next-cursor (get-in page [:paging :cursors :after])
          has-next? (some? (get-in page [:paging :next]))
          ordered-posts (fn [items]
                          (->> items
                               (reduce (fn [by-id item]
                                         (assoc by-id (:id item) item)) {})
                               vals
                               (sort-by (juxt timestamp :id))
                               vec))]
      (cond
        stopped? (ordered-posts all-posts)
        (not has-next?) (ordered-posts all-posts)
        (or (not (string? next-cursor))
            (str/blank? next-cursor)
            (contains? seen-cursors next-cursor))
        (fail "Instagram pagination did not provide a fresh cursor"
              {:reason :invalid-instagram-pagination})
        :else (recur next-cursor (conj seen-cursors next-cursor)
                     (inc page-count) all-posts)))))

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
                  (json/generate-string
                   (mapv (fn [index item]
                           (cond-> item
                             (and (zero? batch-index) (zero? index)
                                  (seq post-caption))
                             (assoc :caption post-caption)))
                         (range) batch))}}))
             vec)))))

(defn- state-with-seen [state post]
  (-> state
      (update :seen-ids #(->> (cons (:id post) %) distinct (take max-seen-ids) vec))
      (assoc :watermark (str (timestamp post)))))

(defn- persist-state! [path state dry-run?]
  (if dry-run? state (save-state! path state)))

(defn- inspect-post-caption! [post]
  (let [text (caption post)]
    (when (seq text)
      (let [tmp (java.io.File/createTempFile "ig-caption-" ".txt")]
        (try
          (spit tmp text)
          (preflight/inspect-outbound! (.getPath tmp) {:instagram-watch/caption? true})
          (finally
            (.delete tmp)))))))

(defn- deliver-post! [state path post send-fn chat-id dry-run?]
  (inspect-post-caption! post)
  (let [batches (post-batches post)
        start (get-in state [:pending-batches (:id post)] 0)]
    (when-not (and (integer? start) (<= 0 start (count batches)))
      (fail "Instagram delivery checkpoint is invalid" {:reason :invalid-checkpoint}))
    (loop [index start current state]
      (if (= index (count batches))
        (persist-state! path
                        (-> (state-with-seen current post)
                            (update :pending-batches dissoc (:id post)))
                        dry-run?)
        (let [{:keys [method payload]} (nth batches index)]
          (when-not dry-run? (send-fn method payload chat-id))
          (recur (inc index)
                 (persist-state! path
                                 (assoc-in current [:pending-batches (:id post)]
                                           (inc index))
                                 dry-run?)))))))

(defn run-once!
  "Poll once; the first poll establishes a no-backfill baseline, and --dry-run never sends or writes state."
  [{:keys [settings telegram-config route path request-fn send-fn now dry-run?]
    :or {request-fn http/request
         now #(Instant/now)
         dry-run? false}}]
  (let [settings settings
        chat-id (authorized-destination! telegram-config route)
        path (or path (state-path))
        send-fn (or send-fn
                    (fn [method payload destination]
                      (telegram/post-api telegram-config (keyword method) payload
                                         {:chat-id destination} {})))
        {:keys [mode access-token expected-username]} (validate-settings! settings)
        embed-feed (when (= :public-embed mode)
                     (fetch-public-embed! request-fn expected-username))
        account (if (= :public-embed mode)
                  (:account embed-feed)
                  (account! request-fn access-token))
        previews (atom [])
        deliver! (if dry-run?
                   (fn [method payload destination]
                     (swap! previews conj {:method method :chat-id destination
                                           :media-items (if (= method "sendMediaGroup")
                                                          (count (json/parse-string
                                                                  (get payload "media") true))
                                                          1)}))
                   send-fn)]
    (when-not (= expected-username (:username account))
      (fail "Instagram account does not match its explicit subscription"
            {:reason :instagram-account-mismatch}))
    (aio/with-file-lock
     (str path ".lock")
     (fn []
       (let [saved (read-state path)]
         (same-account! saved account)
         (if-not saved
           (let [media (if (= :public-embed mode)
                         (media-in-feed! (:posts embed-feed))
                         (media-in-feed! (:data (fetch-page request-fn access-token (:user-id account) nil))))
                 initial {:version 1
                          :instagram-user-id (:user-id account)
                          :username (:username account)
                          :seen-ids (mapv :id media)
                          :pending-batches {}
                          :watermark (some->> media (map timestamp) seq sort last str)
                          :initialized-at (str (now))}]
             (persist-state! path initial dry-run?)
             {:status (if dry-run? :dry-run :initialized)
              :mode mode
              :account (:username account)
              :baseline-posts (count media)
              :destination-chat-id chat-id})
           (let [boundary {:seen-ids (set (:seen-ids saved))
                           :watermark (some-> (:watermark saved) Instant/parse)}
                 posts (if (= :public-embed mode)
                         ;; Public embed returns at most 6 posts and may lead with
                         ;; pinned posts, so scan the entire slice rather than
                         ;; stopping at the first seen ID.
                         (->> (media-in-feed! (:posts embed-feed))
                              (remove #(or (contains? (:seen-ids boundary) (:id %))
                                           (and (:watermark boundary)
                                                (.isBefore (timestamp %) ^Instant (:watermark boundary)))))
                              (sort-by (juxt timestamp :id))
                              vec)
                         (posts-since request-fn access-token account boundary))
                 updated (reduce #(deliver-post! %1 path %2 deliver! chat-id dry-run?)
                                 saved posts)]
             {:status (if dry-run? :dry-run :ok)
              :mode mode
              :account (:username account)
              :new-posts (count posts)
              :destination-chat-id chat-id
              :preview (when dry-run?
                         {:posts (mapv :id posts) :batches @previews})
              :state updated})))))))

(defn- parse-cli-args [args]
  (loop [[flag & more] args opts {}]
    (if-not flag
      opts
      (case flag
        "--dry-run" (recur more (assoc opts :dry-run? true))
        "--public-embed" (recur more (assoc opts :mode :public-embed))
        "--username" (recur (rest more) (assoc opts :username (first more)))
        "--chat-id" (recur (rest more) (assoc opts :chat-id (some-> (first more) parse-long)))
        (recur more opts)))))

(defn -main
  "Run one Instagram poll (:public-embed zero-login or :graph-api); pass --dry-run to inspect."
  [& args]
  (let [{:keys [dry-run? mode username chat-id]} (parse-cli-args args)
        app-config (config/load-config)
        settings-file (io/file (settings-path))
        settings (cond
                   (= :public-embed mode)
                   {:mode :public-embed
                    :expected-username (or username expected-username)}

                   (.isFile settings-file)
                   (private-settings! (settings-path))

                   :else
                   {:mode :public-embed
                    :expected-username (or username expected-username)})
        effective-chat-id (or chat-id (:chat-id settings))
        allowed-user (first (get-in app-config [:telegram :allowed-user-ids]))
        route (if effective-chat-id
                {:chat-id effective-chat-id
                 :destination-kind :channel
                 :publisher-id allowed-user}
                (try
                  (edn/read-string (slurp (io/file (config/home) "state" "social-video"
                                                    "channel-route.edn")))
                  (catch Exception e
                    (binding [*out* *err*]
                      (println "[instagram-watch] could not read channel-route.edn:" (.getMessage e)))
                    nil)))
        result (run-once! {:settings settings
                           :telegram-config app-config
                           :route route
                           :dry-run? (boolean dry-run?)})]
    (println (pr-str (dissoc result :state)))))
