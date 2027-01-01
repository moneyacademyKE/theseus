(ns bb-agent.tiktok-watch
  "Hourly public TikTok creator watch for the registered broadcast channel.
   Checks watched creators in state/social-video/creators.edn via yt-dlp,
   baselines new creators quietly on first check, and delivers strictly new
   posts through bb-agent.telegram-social-video/deliver-channel-video-outcome!
   with terminal-only seen merging, per-candidate failure isolation, per-tick
   delivery caps, and slot-aligned download timeouts."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.social-video-claim :as claim]
            [bb-agent.telegram-social-video :as intake]
            [cheshire.core :as json])
  (:import [java.time Instant]))

(def default-chat-id -1006088420675)
(def batch-size 20)
(def default-slot-timeout-ms (* 4 60 1000)) ; 4 min: leave 60s headroom under the 300s schedule kill
(def default-profile-fetch-timeout-ms (* 30 1000))
(def default-download-timeout-ms (* 60 1000))
(def default-max-deliver-per-creator 3)
(def default-max-deliver-per-tick 3)

(defn effective-download-timeout-ms
  "Compute a per-video download timeout strictly bounded by slot-timeout-ms and
   max-per-tick so the watch slot always outlives the downloads it contains."
  [slot-timeout-ms max-per-tick requested-download-ms]
  (let [slot (max 5000 (long (or slot-timeout-ms default-slot-timeout-ms)))
        cap (max 1 (long (or max-per-tick default-max-deliver-per-tick)))
        reserve (min 60000 (quot slot 4))
        per-slot-share (quot (max 1000 (- slot reserve)) cap)
        requested (long (or requested-download-ms default-download-timeout-ms))]
    (max 1000 (min requested per-slot-share))))

(defn fetch-profile-posts
  ([handle] (fetch-profile-posts handle default-profile-fetch-timeout-ms))
  ([handle timeout-ms]
   (let [profile (str "https://www.tiktok.com/@" handle)
         res @(p/process ["yt-dlp" "--flat-playlist" "--playlist-end" (str batch-size)
                          "--dump-single-json" "--skip-download" profile]
                         {:out :string :err :string :timeout (long timeout-ms)})]
     (when-not (zero? (:exit res))
       (throw (ex-info "TikTok profile fetch failed"
                       {:handle handle :exit (:exit res)
                        :stderr (subs (str (:err res)) 0 (min 300 (count (str (:err res)))))})))
     (let [data (json/parse-string (:out res) true)]
       (->> (:entries data)
            (keep (fn [entry]
                    (let [id (str (:id entry))
                          raw-url (or (:url entry) (str profile "/video/" id))
                          parsed ((resolve 'bb-agent.telegram-social-video/parse-tiktok-video-url) raw-url)]
                      (when (and parsed (re-matches #"\d{10,25}" id))
                        {:id id :url (:url parsed) :timestamp (:timestamp entry)}))))
            (sort-by (fn [e] (or (:timestamp e) 0)) >)
            vec)))))

(defn normalize-delivery-result
  "Normalize either a structured outcome map, a positive integer message-id, or nil."
  [res]
  (cond
    (and (map? res) (keyword? (:outcome res)))
    (if (and (= :delivered (:outcome res))
             (not (pos-int? (:message-id res))))
      {:outcome :in-flight :reason :missing-message-id}
      res)

    (pos-int? res)
    {:outcome :delivered :message-id res}

    :else
    {:outcome :in-flight :reason :unconfirmed-nil}))

(defn- attempt-candidate [deliver-fn url]
  (try
    (normalize-delivery-result (deliver-fn url))
    (catch Exception e
      (let [reason (or (:reason (ex-data e)) :processing)]
        (if (claim/terminal-failure-reason? reason)
          {:outcome :suppressed :reason reason :error (ex-message e)}
          {:outcome :failed :reason reason :error (ex-message e)})))))

(defn- merge-seen-ids [new-ids existing-ids]
  (->> (concat new-ids (filter string? existing-ids))
       distinct
       (take 500)
       vec))

(defn- merge-seen-file! [spath seen-updates]
  (aio/with-file-lock (str spath ".lock")
    (fn []
      (let [disk (or (aio/read-edn-safe spath {}) {})
            merged (reduce-kv
                    (fn [acc handle {:keys [post-ids checked-at last-posts]}]
                      (let [cur (get acc handle {})
                            combined-ids (merge-seen-ids post-ids (:post-ids cur))
                            entry (cond-> (assoc cur :post-ids combined-ids)
                                    checked-at (assoc :checked-at checked-at)
                                    (seq last-posts) (assoc :last-posts last-posts))]
                        (assoc acc handle entry)))
                    disk
                    seen-updates)]
        (aio/write-private-file! spath (pr-str merged))))))

(defn- process-creator
  [{:keys [seen* remaining-budget] :as acc}
   handle
   {:keys [dry-run? fetch-fn deliver-fn now now-ms deadline-ms
           download-timeout-ms max-deliver-per-creator]}]
  (try
    (let [existing (get seen* handle {})
          posts (fetch-fn handle)
          known (set (filter string? (:post-ids existing)))
          first-check? (nil? (:checked-at existing))
          unseen (if first-check?
                   []
                   (->> posts
                        (remove #(contains? known (:id %)))
                        reverse
                        vec))
          candidates (if dry-run?
                       []
                       (vec (take max-deliver-per-creator unseen)))
          capped-out (- (count unseen) (count candidates))]
      (if first-check?
        (-> acc
            (assoc-in [:seen* handle]
                      {:post-ids (merge-seen-ids (map :id posts) (:post-ids existing))
                       :checked-at now
                       :last-posts (:last-posts existing)})
            (update :baselined conj handle))
        (let [state
              (reduce
               (fn [{:keys [budget] :as st} {:keys [id url timestamp]}]
                 (let [time-left-ms (- deadline-ms (now-ms))]
                   (if (or (<= budget 0) (< time-left-ms download-timeout-ms))
                     (update st :deferred conj id)
                     (let [{:keys [outcome message-id reason error]} (attempt-candidate deliver-fn url)
                           consumes-budget? (or (= :delivered outcome)
                                                (= :failed outcome)
                                                (and (= :suppressed outcome) (some? error)))]
                       (cond-> st
                         consumes-budget? (update :budget dec)
                         (= :delivered outcome)
                         (-> (update :delivered conj {:id id :url url :timestamp timestamp
                                                      :sent-message-id message-id :sent-at now})
                             (update :terminal-ids conj id))

                         (= :suppressed outcome)
                         (-> (update :suppressed conj {:handle handle :id id :url url :reason reason})
                             (update :terminal-ids conj id))

                         (= :in-flight outcome)
                         (update :deferred conj id)

                         (= :failed outcome)
                         (update :errors conj {:handle handle :id id :url url
                                               :reason reason :error error}))))))
               {:budget remaining-budget
                :delivered []
                :suppressed []
                :deferred []
                :terminal-ids []
                :errors []}
               candidates)
              merged-ids (merge-seen-ids (:terminal-ids state) (:post-ids existing))
              next-last-posts (if (seq (:delivered state))
                                (:delivered state)
                                (:last-posts existing))]
          (-> acc
              (assoc :remaining-budget (:budget state))
              (assoc-in [:seen* handle]
                        {:post-ids merged-ids
                         :checked-at now
                         :last-posts next-last-posts})
              (update :delivered into (:delivered state))
              (update :suppressed into (:suppressed state))
              (update :deferred + capped-out (count (:deferred state)))
              (update :errors into (:errors state))))))
    (catch Exception e
      (update acc :errors conj {:handle handle :error (ex-message e)}))))

(defn tick!
  "Check all watched creators; baseline new creators quietly, deliver strictly
   newer posts when not dry-run. Merges only terminal outcomes into creator-seen.edn,
   isolates per-candidate failures, caps deliveries per tick, and aligns download
   budgets to the slot timeout."
  [opts]
  (let [chat-id (or (:chat-id opts) default-chat-id)
        dry-run? (boolean (:dry-run? opts))
        slot-timeout-ms (long (or (:slot-timeout-ms opts) default-slot-timeout-ms))
        max-per-tick (long (or (:max-deliver-per-tick opts) default-max-deliver-per-tick))
        max-per-creator (long (or (:max-deliver-per-creator opts) default-max-deliver-per-creator))
        dl-timeout-ms (effective-download-timeout-ms
                       slot-timeout-ms max-per-tick (:download-timeout-ms opts))
        profile-timeout-ms (min (long (or (:profile-fetch-timeout-ms opts)
                                          default-profile-fetch-timeout-ms))
                                (quot slot-timeout-ms 2))
        now-ms (or (:now-ms opts) #(System/currentTimeMillis))
        now-str (str (or (:now opts) (Instant/now)))
        deadline-ms (+ (now-ms) slot-timeout-ms)
        fetch-fn (or (:fetch-fn opts) #(fetch-profile-posts % profile-timeout-ms))
        deliver-fn (or (:deliver-fn opts)
                       #(intake/deliver-channel-video-outcome!
                         (config/load-config) chat-id %
                         {:timeout-ms dl-timeout-ms}))
        cpath (intake/creators-path)
        spath (intake/creator-seen-path)
        creators (or (aio/read-edn-safe cpath {}) {})
        seen (or (aio/read-edn-safe spath {}) {})
        ctx {:dry-run? dry-run?
             :fetch-fn fetch-fn
             :deliver-fn deliver-fn
             :now now-str
             :now-ms now-ms
             :deadline-ms deadline-ms
             :download-timeout-ms dl-timeout-ms
             :max-deliver-per-creator max-per-creator}
        result (reduce
                (fn [acc handle]
                  (if (< (- deadline-ms (now-ms)) profile-timeout-ms)
                    (update acc :skipped-creators conj handle)
                    (process-creator acc handle ctx)))
                {:seen* seen
                 :delivered []
                 :suppressed []
                 :deferred 0
                 :baselined []
                 :errors []
                 :skipped-creators []
                 :remaining-budget max-per-tick}
                (sort (keys creators)))]
    (when-not dry-run?
      (merge-seen-file! spath (:seen* result)))
    {:creators (count creators)
     :baselined (:baselined result)
     :delivered (count (:delivered result))
     :suppressed (count (:suppressed result))
     :deferred (:deferred result)
     :skipped-creators (count (:skipped-creators result))
     :slot-timeout-ms slot-timeout-ms
     :download-timeout-ms dl-timeout-ms
     :errors (:errors result)}))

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
