(ns bb-agent.instagram-subscriptions
  "Private creator subscriptions established by confirmed Instagram deliveries."
  (:require [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(defn registry-path []
  (str (config/home) "/state/instagram-watch/creators.edn"))

(defn creators []
  (or (aio/read-edn-safe (registry-path) {}) {}))

(defn creator-state-path [username]
  (when-not (and (string? username) (re-matches #"[a-z0-9_.]{1,30}" username))
    (throw (ex-info "Invalid Instagram creator handle" {:reason :invalid-creator})))
  (str (config/home) "/state/instagram-watch/creators/" username ".edn"))

(defn record-delivery!
  "Subscribe a verified post owner, retaining a no-backfill boundary and delivered IDs."
  [post chat-id]
  (let [owner (:owner post)
        username (some-> (:username owner) str/lower-case)
        user-id (:id owner)
        post-id (:id post)]
    (when (and (string? username) (re-matches #"[a-z0-9_.]{1,30}" username)
               (string? user-id) (re-matches #"[0-9]+" user-id)
               (string? post-id) (re-matches #"[0-9]+" post-id)
               (integer? chat-id) (neg? chat-id))
      (let [path (registry-path) now (str (java.time.Instant/now))]
        (aio/with-file-lock (str path ".lock")
          (fn []
            (let [entries (creators) old (get entries username)]
              (when (and old (or (not= user-id (:user-id old))
                                 (not= chat-id (:chat-id old))))
                (throw (ex-info "Instagram subscription identity or destination changed"
                                {:reason :subscription-mismatch})))
              (let [entry (merge old {:username username :user-id user-id :chat-id chat-id
                                     :added-at (or (:added-at old) now)
                                     :seen-ids (->> (cons post-id (:seen-ids old)) distinct (take 1000) vec)})]
                (aio/write-private-file! path (pr-str (assoc entries username entry)))
                entry))))))))
