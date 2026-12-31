(ns bb-agent.social-video
  "Babashka media pipeline for public social video posts. No Telegram or model dependency."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [bb-agent.instagram-media :as instagram]
            [babashka.process :as proc]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.net URI]))

(def ^:private hosts
  {"youtu.be" :youtube "youtube.com" :youtube "www.youtube.com" :youtube
   "www.youtube-nocookie.com" :youtube "youtube-nocookie.com" :youtube
   "m.youtube.com" :youtube "music.youtube.com" :youtube
   "instagram.com" :instagram "www.instagram.com" :instagram "m.instagram.com" :instagram
   "x.com" :twitter "www.x.com" :twitter "mobile.x.com" :twitter
   "twitter.com" :twitter "www.twitter.com" :twitter "mobile.twitter.com" :twitter
   "t.co" :twitter "tiktok.com" :tiktok "www.tiktok.com" :tiktok
   "m.tiktok.com" :tiktok "vm.tiktok.com" :tiktok "vt.tiktok.com" :tiktok})

(defn- video-url [host path query platform]
  (case platform
    :youtube (let [id (cond
                        (= host "youtu.be") (second (re-matches #"/([\w-]{11})/?" path))
                        (= path "/watch") (second (re-find #"(?:^|&)v=([\w-]{11})(?:&|$)" (or query "")))
                        :else (second (re-matches #"/(?:shorts|live|embed|v)/([\w-]{11})/?" path)))]
               (when id (str "https://www.youtube.com/watch?v=" id)))
    :instagram (if (re-matches #"/share/(?:reel/|p/)?[\w-]+/?" path)
                 (str "https://www.instagram.com" path)
                 (when-let [[_ kind id] (re-matches #"/(?:[\w.]+/)?(reels?|p|tv)/([\w-]+)/?" path)]
                   (str "https://www.instagram.com/" (if (= "reels" kind) "reel" kind) "/" id "/")))
    :twitter (if (= host "t.co")
               (when (re-matches #"/[\w-]+/?" path) (str "https://t.co" path))
               (when-let [[_ id index] (re-matches #"/(?:\w+|i/web)/status/(\d+)(?:/(?:video/(\d+)|photo/\d+))?/?" path)]
                 (str "https://x.com/i/web/status/" id (when (and index (not= "1" index)) (str "/video/" index)))))
    :tiktok (cond
              (#{"vm.tiktok.com" "vt.tiktok.com"} host)
              (when-let [[_ id] (re-matches #"/([\w-]+)/?" path)] (str "https://" host "/" id "/"))
              (re-matches #"/(?:@[\w.]+/video/\d+|t/[\w-]+)/?" path)
              (str "https://www.tiktok.com" path))
    nil))

(defn- canonical-url [s]
  (try
    (let [s (str/replace s #"[.,!?;:)\]}]+$" "")
          uri (URI. (if (re-find #"(?i)^https?://" s) s (str "https://" s)))
          host (some-> (.getHost uri) str/lower-case)
          platform (hosts host)]
      (when (and platform (nil? (.getRawUserInfo uri)) (= -1 (.getPort uri)))
        (video-url host (.getRawPath uri) (.getRawQuery uri) platform)))
    (catch java.net.URISyntaxException _ nil)))

(defn links
  "Extract distinct, canonical video links, not profile, playlist or arbitrary URLs."
  [text]
  (->> (re-seq #"(?i)(?:https?://[^\s<>\"']+|(?<![\w./@:-])(?:www\.|m\.|mobile\.|music\.|vm\.|vt\.)?(?:youtube(?:-nocookie)?\.com|youtu\.be|instagram\.com|twitter\.com|x\.com|t\.co|tiktok\.com)/[^\s<>\"']+)"
               (or text ""))
       (keep canonical-url)
       distinct
       vec))

(defn find-executable [name]
  (or (some-> (fs/which name) str)
      (some (fn [dir]
              (let [p (fs/path dir name)]
                (when (and (fs/regular-file? p) (fs/executable? p)) (str p))))
            ["/opt/homebrew/bin" "/usr/local/bin"])))

(defn run-command! [argv timeout-ms]
  (let [p (apply proc/process {:out :string :err :string :in :close :shutdown proc/destroy-tree} argv)]
    (try
      (let [result (deref p timeout-ms ::timeout)]
        (if (= ::timeout result)
          {:exit 124 :err "Process timed out"}
          result))
      (finally
        (when (.isAlive (:proc p)) (proc/destroy-tree p))))))

(def ^:private extractors "youtube,instagram,twitter,tiktok,vm\\.tiktok")
(def ^:private max-bytes 1950000000)
(def ^:private max-duration 10800)
(def download-ms (* 15 60 1000))
(def ^:dynamic *download-timeout-ms* nil)

(defn effective-download-ms
  "Active download/normalize subprocess budget in milliseconds."
  []
  (let [ms *download-timeout-ms*]
    (if (and (integer? ms) (pos? ms)) ms download-ms)))

(defn- failure [reason message]
  (ex-info message {:reason reason}))

(defn- short-link? [url]
  (or (str/starts-with? url "https://t.co/")
      (str/starts-with? url "https://www.instagram.com/share/")))

(def ^:private short-link-client
  (delay (http/client {:follow-redirects :never :connect-timeout 7000})))

(defn resolve-link!
  "Resolve the supported share wrappers without handing yt-dlp an arbitrary redirect."
  [url]
  (loop [url url hops 0]
    (if-not (short-link? url)
      url
      (let [{:keys [status headers]}
            (when (< hops 3)
              (try
                (http/head url {:client @short-link-client :timeout 10000 :throw false
                                :headers {"user-agent" "Mozilla/5.0"}})
                (catch Exception _ (throw (failure :network "The sharing link could not be reached.")))))
            location (get headers "location")
            location (if (sequential? location) (first location) location)
            target (when (and (#{301 302 303 307 308} status) location)
                     (try
                       (canonical-url (str (.resolve (URI. url) ^String location)))
                       (catch IllegalArgumentException _ nil)))]
        (if target
          (recur target (inc hops))
          (throw (failure :share-link "This share link did not resolve to a supported video post.")))))))

(defn- download-error [{:keys [exit err]}]
  (cond
    (= 124 exit) :timeout
    (re-find #"(?i)private|sign.?in|log.?in|not available in your country|drm|removed|not available anymore|age.restricted" err) :unavailable
    (re-find #"(?i)no videos?|no media|does not contain|doesn't contain|not a video|no formats found" err) :no-video
    (re-find #"(?i)requested format|did not get any data blocks|http error 403|fragment.+not found" err) :format
    (re-find #"(?i)http error (429|50\d)|timed? ?out|network is unreachable|connection|temporary failure" err) :network
    :else :extractor))

(defn- download-argv [{:keys [yt-dlp ffmpeg js-runtime]} url dir fallback?]
  (into (cond-> [yt-dlp "--ignore-config" "--no-plugin-dirs" "--no-remote-components"
                 "--no-js-runtimes"]
          js-runtime (into ["--js-runtimes" js-runtime]))
        ["--use-extractors" extractors
         "--ffmpeg-location" ffmpeg "--no-playlist" "--playlist-items" "1"
         "--no-progress" "--no-warnings" "--no-cache-dir" "--socket-timeout" "15"
         "--retries" "2" "--fragment-retries" "2" "--abort-on-unavailable-fragments"
         "--max-filesize" (str max-bytes)
         "--match-filters" (str "!is_live & !is_upcoming & duration <=? " max-duration)
         "--merge-output-format" "mkv"
         "-f" (if fallback? "b/bv*+ba/bv*" "bv*+ba/b/bv*")
         "-S" (if fallback? "res:1080,proto:https,vcodec:h264,acodec:aac,fps" "res:1080,fps,vcodec:h264,acodec:aac")
         "-o" (str (fs/path dir (if fallback? "fallback.%(ext)s" "source.%(ext)s")))
         "--print" "after_move:%(.{title,filepath})j" "--" url]))

(defn download! [tools url dir]
  (loop [fallback? false]
    (let [{:keys [exit out] :as result} (run-command! (download-argv tools url dir fallback?) (effective-download-ms))]
      (if (zero? exit)
        (let [{:keys [filepath title]} (try (json/parse-string (str/trim out) true)
                                           (catch Exception e (recovered/report! :bb-agent.social-video/download! e)))]
          (when-not (and filepath
                         (= (fs/normalize (fs/absolutize dir)) (fs/parent (fs/normalize (fs/absolutize filepath))))
                         (fs/regular-file? filepath {:nofollow-links true}))
            (throw (failure :no-video "No video was downloaded (no video, live, or over the download limits).")))
          {:path filepath :title title})
        (let [reason (download-error (update result :err #(or % "")))]
          (if (and (not fallback?) (#{:format :network} reason))
            (recur true)
            (throw (failure reason
                            (case reason
                              :unavailable "The video is private, restricted, or no longer available."
                              :no-video "The post has no downloadable video."
                              :timeout "The download timed out."
                              :network "The platform could not be reached after retrying."
                              :format "No downloadable video format was available after retrying."
                              "The platform extractor could not read this video.")))))))))

(defn- parse-rate [s]
  (let [[num den] (some-> s (str/split #"/"))
        n (some-> num parse-double)
        d (if den (parse-double den) 1.0)]
    (when (and n d (pos? d)) (/ n d))))

(defn- probe! [{:keys [ffprobe]} path]
  (let [{:keys [exit out]} (run-command!
                            [ffprobe "-v" "error" "-protocol_whitelist" "file"
                             "-show_streams" "-show_format" "-of" "json" path] 30000)
        {:keys [streams format]} (when (zero? exit) (json/parse-string out true))
        v (first (filter #(and (= "video" (:codec_type %)) (not= 1 (get-in % [:disposition :attached_pic]))) streams))
        a (first (filter #(= "audio" (:codec_type %)) streams))
        duration (some-> (:duration format) parse-double)]
    (when-not (and (pos-int? (:width v)) (pos-int? (:height v))
                   duration (Double/isFinite duration) (pos? duration))
      (throw (failure :no-video "The downloaded file does not contain a playable video.")))
    {:width (:width v) :height (:height v) :pixel-format (:pix_fmt v)
     :video-codec (:codec_name v) :audio-codec (:codec_name a)
     :duration duration :fps (parse-rate (:avg_frame_rate v))
     :rotation (or (some :rotation (:side_data_list v)) 0)
     :format-name (:format_name format)}))

(defn- fits? [width height]
  (and (<= (min width height) 1080) (<= (max width height) 1920)))

(defn target-maxrate-kbps
  "Compute a bounded H.264 video bitrate cap (kbps) targeting <= 42 MB total
   so re-encoded HEVC/VP9 clips stay under Telegram Bot API's 45 MB fast-path
   instead of bloating 4x into slow MTProto uploads (ADR 0198)."
  [duration]
  (if (and (number? duration) (pos? (double duration)))
    (let [budget-kbps (- (quot (* 42 8192) (max 1 (long (Math/ceil (double duration))))) 160)]
      (long (min 3500 (max 500 budget-kbps))))
    2800))

(defn normalize-args [source target {:keys [width height video-codec pixel-format audio-codec rotation duration]}]
  (let [fits (fits? width height)
        copy-video? (and fits (= "h264" video-codec) (= "yuv420p" pixel-format) (zero? (or rotation 0)))
        landscape? (if (zero? (mod (or rotation 0) 180)) (>= width height) (>= height width))
        maxrate (target-maxrate-kbps duration)]
    (-> ["-nostdin" "-hide_banner" "-loglevel" "error" "-xerror" "-y"
         "-protocol_whitelist" "file" "-i" source "-map" "0:V:0" "-map" "0:a:0?"
         "-map_metadata" "-1" "-map_chapters" "-1"]
        (into (if copy-video? ["-c:v" "copy"]
                  ["-vf" (str "scale=" (if landscape? "1920:1080" "1080:1920")
                              ":force_original_aspect_ratio=decrease:force_divisible_by=2"
                              ":reset_sar=1")
                   "-c:v" "libx264" "-preset" "fast" "-crf" "24"
                   "-maxrate" (str maxrate "k") "-bufsize" (str (* 2 maxrate) "k")
                   "-pix_fmt" "yuv420p"]))
        (into (if (or (nil? audio-codec) (= "aac" audio-codec)) ["-c:a" "copy"]
                  ["-c:a" "aac" "-b:a" "160k" "-ac" "2"]))
        (into ["-movflags" "+faststart" target]))))

(defn normalize! [{:keys [ffmpeg] :as tools} source target]
  (let [input (probe! tools source)
        argv (normalize-args source target input)
        ;; For smaller non-H.264 sources only normalize odd dimensions, never upscale.
        argv (if (fits? (:width input) (:height input))
               (mapv #(if (str/starts-with? % "scale=") "scale=trunc(iw/2)*2:trunc(ih/2)*2:reset_sar=1" %) argv)
               argv)
        result (run-command! (into [ffmpeg] argv) (effective-download-ms))]
    (when-not (zero? (:exit result))
      (throw (failure :encode "FFmpeg could not produce a playable MP4 from this source.")))
    (when-not (<= 1 (fs/size target) max-bytes)
      (throw (failure :size "The playable video is too large for Telegram.")))
    (let [{:keys [width height video-codec pixel-format audio-codec format-name] :as output} (probe! tools target)]
      (when-not (and (str/includes? (or format-name "") "mp4") (fits? width height)
                     (= "h264" video-codec) (= "yuv420p" pixel-format)
                     (or (nil? audio-codec) (= "aac" audio-codec))
                     (= (boolean (:audio-codec input)) (boolean audio-codec)))
        (throw (failure :encode "The MP4 did not pass the video or audio compatibility check.")))
      (assoc output :path target))))

(defn- tools! []
  (assoc (into {} (for [name ["yt-dlp" "ffmpeg" "ffprobe"]]
                    [(keyword name) (or (find-executable name)
                                        (throw (failure :dependency (str name " is not installed."))))]))
         :js-runtime (some (fn [name] (when-let [bin (find-executable name)] (str name ":" bin)))
                           ["deno" "node"])))

(defn with-video!
  "Download and verify one video, call f with the media metadata, then delete temporary files."
  [url f]
  (let [url (or (canonical-url url) (throw (failure :unsupported "Unsupported social video link.")))
        tools (tools!)
        dir (fs/create-temp-dir {:prefix "theseus-social-video-"})]
    (try
      (let [resolved (resolve-link! url)
            {:keys [path title]} (download! tools resolved dir)
            media (normalize! tools path (str (fs/path dir "video.mp4")))]
        (f (assoc media :title title :resolved-url resolved)))
      (finally
        (try (fs/delete-tree dir)
             (catch Exception _
               (binding [*out* *err*] (println "Could not remove temporary video files."))))))))

(defn with-media!
  "Dispatch Instagram photos/carousels without the video extractor; keep other videos unchanged."
  [url f]
  (let [canonical (or (canonical-url url) (throw (failure :unsupported "Unsupported social media link.")))
        resolved (resolve-link! canonical)]
    (if (str/starts-with? resolved "https://www.instagram.com/")
      (let [post (try
                   (instagram/fetch-post! resolved)
                   (catch Exception e
                     (if (and (re-find #"/(?:reel|tv)/" resolved)
                              (#{:no-media :network :unavailable} (:reason (ex-data e))))
                       nil
                       (throw e))))]
        (if (and post (not (instagram/video-post? post)))
          (do
            (instagram/inspect-post-caption! post)
            (instagram/post-batches post)
            (f {:instagram-post post :resolved-url resolved}))
          (with-video! resolved (fn [media] (f (cond-> media post (assoc :instagram-post post)))))))
      (with-video! resolved f))))

(defn -main [& [url output]]
  (when-not (and url output)
    (binding [*out* *err*] (println "Usage: bb -m bb-agent.social-video <url> <output.mp4>"))
    (System/exit 2))
  (try
    (println (pr-str (with-video! url (fn [{:keys [path] :as media}]
                                        (fs/copy path output)
                                        (assoc media :path output)))))
    (catch Exception e
      (binding [*out* *err*] (println (ex-message e)))
      (System/exit 1))))
