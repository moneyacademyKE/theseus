#!/usr/bin/env bb
(ns tiktok-watch
  "Hourly public TikTok creator watch for the registered broadcast channel.
   Checks watched creators in state/social-video/creators.edn via yt-dlp,
   baselines new creators quietly on first check, and delivers strictly new
   posts through bb-agent.telegram-social-video/deliver-channel-video!."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.telegram-social-video :as intake]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def ^:private default-chat-id -1006088420675)
(def ^:private batch-size 20)
(def ^:private max-deliver-per-creator 5)

(defn- fetch-profile-posts [handle]
  (let [profile (str "https://www.tiktok.com/@" handle)
        res @(p/process ["yt-dlp" "--flat-playlist" "--playlist-end" (str batch-size)
                         "--dump-single-json" "--skip-download" profile]
                        {:out :string :err :string :timeout 120000})]
    (when-not (zero? (:exit res))
      (throw (ex-info "TikTok profile fetch failed"
                      {:handle handle :exit (:exit res)
                       :stderr (subs (str (:err res)) 0 (min 300 (count (str (:err res)))))})))
    (let [data (json/parse-string (:out res) true)]
      (->> (:entries data)
           (keep (fn [entry]
                   (let [id (str (:id entry))
                         raw-url (or (:url entry) (str profile "/video/" id))
                         parsed (intake/parse-tiktok-video-url raw-url)]
                     (when (and parsed (re-matches #"\d{10,25}" id))
                       {:id id :url (:url parsed) :timestamp (:timestamp entry)}))))
           (sort-by (fn [e] (or (:timestamp e) 0)) >)
           vec))))

(defn tick!
  "Check all watched creators; baseline new creators quietly, deliver strictly
   newer posts when not dry-run. Returns summary map."
  [{:keys [chat-id dry-run? fetch-fn deliver-fn]
    :or {chat-id default-chat-id
         dry-run? false
         fetch-fn fetch-profile-posts
         deliver-fn #(intake/deliver-channel-video! (config/load-config) chat-id %)}}]
  (let [cpath (intake/creators-path)
        spath (intake/creator-seen-path)
        creators (or (aio/read-edn-safe cpath {}) {})
        seen (or (aio/read-edn-safe spath {}) {})
        now (str (java.time.Instant/now))
        {:keys [seen* delivered baselined errors]}
        (reduce-kv
         (fn [acc handle _creator]
           (try
             (let [existing (get (:seen* acc) handle {})
                   posts (fetch-fn handle)
                   known (set (filter string? (:post-ids existing)))
                   first-check? (nil? (:checked-at existing))
                   new-posts (if first-check?
                               []
                               (->> posts
                                    (remove #(contains? known (:id %)))
                                    (take max-deliver-per-creator)
                                    reverse
                                    vec))
                   sent (if (or dry-run? (empty? new-posts))
                          []
                          (mapv (fn [{:keys [id url timestamp]}]
                                  {:id id :url url :timestamp timestamp
                                   :sent-message-id (deliver-fn url) :sent-at now})
                                new-posts))
                   merged-ids (->> (concat (map :id posts) (filter string? (:post-ids existing)))
                                   distinct (take 500) vec)]
               (-> acc
                   (assoc-in [:seen* handle]
                             {:post-ids merged-ids
                              :checked-at now
                              :last-posts (if (seq sent) sent (:last-posts existing))})
                   (update :delivered into sent)
                   (cond-> first-check? (update :baselined conj handle))))
             (catch Exception e
               (update acc :errors conj {:handle handle :error (ex-message e)}))))
         {:seen* seen :delivered [] :baselined [] :errors []}
         creators)]
    (when-not dry-run?
      (aio/with-file-lock (str spath ".lock")
        #(aio/write-private-file! spath (pr-str seen*))))
    {:creators (count creators)
     :baselined baselined
     :delivered (count delivered)
     :errors errors}))

(defn -main [& args]
  (let [arg-set (set args)]
    (cond
      (and (= "--seed" (first args)) (second args))
      (println (pr-str (intake/record-watched-creator! (second args))))

      :else
      (let [lock-path (str (fs/path (config/home) "state" "social-video" "watch.lock"))]
        (fs/create-dirs (fs/parent lock-path))
        (aio/with-file-lock lock-path
          (fn []
            (let [res (tick! {:dry-run? (contains? arg-set "--dry-run")})]
              (println (pr-str res))
              (when (seq (:errors res)) (System/exit 1)))))))))

(when (= (System/getProperty "babashka.file") *file*)
  (apply -main *command-line-args*))
