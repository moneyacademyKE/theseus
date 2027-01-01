(ns bb-agent.social-video-module
  "Stable disk boundary for the separately installed social-video module."
  (:require [babashka.classpath :as classpath]
            [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.string :as str]
            [clojure.edn :as edn]))

(def namespaces
  '[bb-agent.instagram-media bb-agent.instagram-subscriptions
    bb-agent.social-video bb-agent.telegram-social-video bb-agent.instagram-watch])

(defn source-root
  "Explicit override, installed snapshot, then checkout for development."
  []
  (let [selected (or (System/getenv "THESEUS_SOCIAL_VIDEO_DIR")
                     (let [p (fs/path (config/home) "modules/social-video/current")]
                       (when (fs/directory? p) (str p)))
                     (let [p (fs/path (fs/cwd) "modules/social-video")]
                       (when (fs/directory? p) (str p))))]
    (when-not (and selected (fs/directory? selected))
      (throw (ex-info "Social-video module is missing. Run bb social-video:install, then restart Theseus."
                      {:reason :social-video-module-missing :path selected})))
    (str (fs/real-path selected))))

;; Pin the snapshot for this process: an install must not mix old and new files.
(defonce ^:private pinned-root
  (delay
    (let [root (source-root)
          manifest (edn/read-string (slurp (str (fs/path root "module.edn"))))]
      (when-not (and (= :social-video (:module manifest))
                     (= 1 (:api-version manifest))
                     (= namespaces (:namespaces manifest)))
        (throw (ex-info "Social-video module API does not match this binary."
                        {:reason :social-video-module-incompatible :root root})))
      ;; Private module namespaces must resolve against the same pinned snapshot.
      (classpath/add-classpath (str (fs/path root "src")))
      root)))

(defn namespace-file [root ns-sym]
  (when-not (some #{ns-sym} namespaces)
    (throw (ex-info "Not a social-video namespace" {:namespace ns-sym})))
  (str (fs/path root "src"
                (str (-> (str ns-sym) (str/replace "." "/")
                         (str/replace "-" "_")) ".clj"))))

(def private-source-files
  "Dependency-ordered private sources in the pinned snapshot. Loading them by
  file path resolves private requires where dynamic classpath mutation is
  unavailable in the compiled binary."
  ["instagram_media.clj" "instagram_subscriptions.clj" "social_video_claim.clj"
   "social_video.clj" "telegram_social_upload.clj"])

(defn load-file-in-root! [root file]
  (let [path (str (fs/path root "src" "bb_agent" file))]
    (when-not (fs/regular-file? path)
      (throw (ex-info "Social-video module is incomplete; reinstall it before restarting."
                      {:reason :social-video-module-incomplete :path path})))
    (load-file path)))

(defn load-private-namespaces! [root]
  (doseq [file private-source-files]
    (load-file-in-root! root file)))

(defn load-namespace! [ns-sym]
  (let [root @pinned-root]
    (load-private-namespaces! root)
    (let [path (namespace-file root ns-sym)]
      (when-not (fs/regular-file? path)
        (throw (ex-info "Social-video module is incomplete; reinstall it before restarting."
                        {:reason :social-video-module-incomplete :path path})))
      (load-file path))
    ;; tiktok-watch aliases the telegram-social-video entrypoint, so it must load after it.
    (when (= ns-sym 'bb-agent.telegram-social-video)
      (load-file-in-root! root "tiktok_watch.clj"))))
