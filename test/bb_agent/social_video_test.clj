(ns bb-agent.social-video-test
  (:require [babashka.fs :as fs]
            [babashka.http-client :as http]
            [bb-agent.social-video :as video]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest public-video-links-are-canonical-and-platform-limited
  (is (= ["https://www.youtube.com/watch?v=ThrQd_CHGAg"
          "https://www.instagram.com/reel/Ab_12/"
          "https://x.com/i/web/status/1234"
          "https://vm.tiktok.com/Zabc12/"]
         (video/links (str "(https://youtu.be/ThrQd_CHGAg?si=123), "
                           "https://www.youtube.com/shorts/ThrQd_CHGAg "
                           "instagram.com/reel/Ab_12/?igsh=tracking "
                           "https://twitter.com/clip/status/1234/video/1?s=20 "
                           "https://vm.tiktok.com/Zabc12/"))))
  (doseq [url ["file:///tmp/movie.mp4" "https://example.com/x.com/a/status/1"
               "https://x.com.evil.example/a/status/1" "https://someone@x.com/a/status/1"
               "https://x.com:1234/a/status/1" "https://youtube.com/redirect?q=http://localhost/"
               "https://www.youtube.com/playlist?list=X" "https://instagram.com/accounts/login/"
               "https://www.tiktok.com/@somebody" "https://www.tiktok.com/@a/live"]]
    (is (empty? (video/links url)) url)))

(deftest share-wrappers-follow-only-supported-destinations
  (let [seen (atom [])
        start "https://www.instagram.com/share/reel/BAR/"
        link (first (video/links (str start "?igsh=abc")))]
    (is (= start link))
    (with-redefs [http/head (fn [url _]
                             (swap! seen conj url)
                             (case url
                               "https://t.co/abc" {:status 302 :headers {"location" start}}
                               {:status 302 :headers {"location" "/reel/AB_123/?igsh=tracking"}}))]
      (is (= "https://www.instagram.com/reel/AB_123/" (video/resolve-link! "https://t.co/abc")))
      (is (= ["https://t.co/abc" start] @seen)))
    (doseq [target ["http://127.0.0.1/private" "https://instagram.com.evil.test/reel/fake/" start]]
      (reset! seen [])
      (with-redefs [http/head (fn [url _]
                               (swap! seen conj url)
                               {:status 302 :headers {"location" target}})]
        (is (= :share-link (try (video/resolve-link! start)
                               (catch Exception e (:reason (ex-data e))))))
        (is (= (if (= target start) 3 1) (count @seen)))))))

(deftest rendition-path-picks-compatibility-without-wasting-a-reencode
  (let [good {:width 1920 :height 1080 :video-codec "h264" :pixel-format "yuv420p" :audio-codec "aac"}
        args #(str/join " " (video/normalize-args "input.webm" "out.mp4" %))]
    (is (str/includes? (args good) "-c:v copy -c:a copy"))
    (is (str/includes? (args (assoc good :audio-codec "opus")) "-c:v copy -c:a aac"))
    (is (str/includes? (args (assoc good :video-codec "vp9")) "-c:v libx264"))
    (is (str/includes? (args (assoc good :width 2160 :height 3840)) "force_divisible_by=2"))
    (is (str/includes? (args (assoc good :width 1080 :height 1920)) "-c:v copy"))
    (is (str/includes? (args (dissoc good :audio-codec)) "+faststart"))
    (testing "non-H.264 transcode applies duration-bounded maxrate cap (ADR 0198)"
      (is (= 782 (video/target-maxrate-kbps 365)))
      (is (= 3500 (video/target-maxrate-kbps 30)))
      (is (= 500 (video/target-maxrate-kbps 1200)))
      (is (str/includes? (args (assoc good :video-codec "hevc" :duration 365))
                         "-crf 24 -maxrate 782k -bufsize 1564k")))))

(deftest download-failure-recovery-is-bounded-and-does-not-bypass-access
  (let [url "https://x.com/clip/status/1234"
        tools {:yt-dlp "yt-dlp" :ffmpeg "ffmpeg" :ffprobe "ffprobe"}
        plan (fn [f]
               (let [calls (atom [])]
                 (with-redefs [video/run-command! (fn [argv _]
                                                   (swap! calls conj argv)
                                                   (f (count @calls)))]
                   (let [reason (try (video/download! tools url "unused")
                                     (catch Exception e (:reason (ex-data e))))]
                     [reason @calls]))))]
    (let [[reason calls] (plan (fn [_] {:exit 1 :err "ERROR: Private video. Sign in."}))]
      (is (= :unavailable reason))
      (is (= 1 (count calls)))
      (is (= ["--" url] (take-last 2 (first calls))))
      (is (some #{"--ignore-config"} (first calls)))
      (is (some #{"--no-remote-components"} (first calls))))
    (let [[reason [first-call second-call :as calls]]
          (plan (fn [_] {:exit 1 :err "Requested format is not available"}))]
      (is (= :format reason))
      (is (= 2 (count calls)))
      (is (not= first-call second-call)))
    (let [[reason calls] (plan (fn [_] {:exit 0 :out "" :err ""}))]
      (is (= :no-video reason))
      (is (= 1 (count calls)))))
  (testing "unsupported inputs are rejected before starting any subprocess"
    (with-redefs [video/run-command! (fn [& _] (throw (AssertionError. "must not run")))]
      (is (= :unsupported (try (video/with-video! "https://example.org/foo.mp4" identity)
                               (catch Exception e (:reason (ex-data e))))))))
  (testing "dynamic *download-timeout-ms* overrides the default 15m subprocess timeout"
    (let [seen-timeout (atom nil)]
      (with-redefs [video/run-command! (fn [_ timeout-ms]
                                         (reset! seen-timeout timeout-ms)
                                         {:exit 124 :err "Process timed out"})]
        (binding [video/*download-timeout-ms* 45000]
          (is (= 45000 (video/effective-download-ms)))
          (is (= :timeout (try (video/download! {:yt-dlp "yt-dlp" :ffmpeg "ffmpeg" :ffprobe "ffprobe"}
                                                "https://x.com/clip/status/1234" "unused")
                               (catch Exception e (:reason (ex-data e)))))))
        (is (= 45000 @seen-timeout))))))

(deftest actual-ffmpeg-remux-and-transcode
  (when (and (video/find-executable "ffmpeg") (video/find-executable "ffprobe"))
    (let [dir (fs/create-temp-dir {:prefix "social-media-test-"})
          in (str (fs/path dir "vertical.webm"))
          out (str (fs/path dir "video.mp4"))
          tools {:ffmpeg (video/find-executable "ffmpeg") :ffprobe (video/find-executable "ffprobe")}]
      (try
        (is (zero? (:exit (video/run-command!
                           [(:ffmpeg tools) "-nostdin" "-loglevel" "error"
                            "-f" "lavfi" "-i" "testsrc2=s=120x214:r=60:d=1"
                            "-f" "lavfi" "-i" "sine=frequency=700:duration=1"
                            "-c:v" "libvpx-vp9" "-c:a" "libopus" in] 30000))))
        (let [{:keys [height width fps video-codec audio-codec duration]} (video/normalize! tools in out)]
          (is (= [120 214 60.0 "h264" "aac"] [width height fps video-codec audio-codec]))
          (is (pos? duration))
          (is (zero? (:exit (video/run-command! [(:ffmpeg tools) "-nostdin" "-v" "error"
                                                "-xerror" "-i" out "-f" "null" "-"] 30000)))))
        (finally (fs/delete-tree dir))))))
