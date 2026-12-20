(ns bb-agent.telegram-auto-register
  "Auto-register any Telegram group, supergroup, or channel where an existing
   authorized user adds/promotes the bot as administrator.
   Covers both:
   1. Live `my_chat_member` promotion updates from Telegram getUpdates.
   2. Pre-existing admin groups/channels on the next message from an existing
      authorized user (verified via Telegram `getChatMember`)."
  (:require [bb-agent.recovered-failure :as recovered]
            [bb-agent.config :as config]
            [bb-agent.telegram-group :as group]
            [clojure.string :as str]))

(def ^:private admin-statuses #{"administrator" "creator"})
(def ^:private group-channel-types #{"group" "supergroup" "channel"})

(defn admin-status? [status]
  (contains? admin-statuses (some-> status str str/lower-case)))

(defn- member-id? [ids v]
  (boolean
   (and (some? v)
        (not (str/blank? (str v)))
        (some #(and (some? %) (= (str %) (str v))) ids))))

(defn existing-user?
  "True when `user-id` belongs to an already-authorized Telegram user in config."
  [cfg user-id]
  (member-id? (concat (get-in cfg [:telegram :allowed-user-ids])
                      (get-in cfg [:telegram :allowed-chat-ids]))
              user-id))

(defn eligible-admin-event?
  "True when a `my_chat_member` payload represents an existing non-bot user
   adding/promoting the bot to administrator in a group, supergroup, or channel."
  [cfg my-chat-member]
  (let [chat-type (get-in my-chat-member [:chat :type])
        chat-id (get-in my-chat-member [:chat :id])
        actor-id (get-in my-chat-member [:from :id])
        actor-bot? (true? (get-in my-chat-member [:from :is_bot]))
        new-status (get-in my-chat-member [:new_chat_member :status])]
    (boolean
     (and (some? chat-id)
          (contains? group-channel-types chat-type)
          (not actor-bot?)
          (existing-user? cfg actor-id)
          (admin-status? new-status)))))

(defn register-chat!
  "Idempotently register `chat-id` in [:telegram :groups chat-id] and persist
   to config.edn. Returns {:registered? bool :already-registered? bool :chat-id id :cfg cfg*}."
  [cfg chat-id]
  (if (group/group-config cfg chat-id)
    {:registered? false :already-registered? true :chat-id chat-id :cfg cfg}
    (let [disk-cfg (or (try (config/load-config) (catch Exception e (recovered/report! :bb-agent.telegram-auto-register/register-chat! e))) cfg)
          allowed (vec (or (seq (get-in disk-cfg [:telegram :allowed-user-ids]))
                           (seq (get-in disk-cfg [:telegram :allowed-chat-ids]))
                           []))
          entry {:allowed-user-ids allowed
                 :open true
                 :respond-to :all}
          updated (assoc-in disk-cfg [:telegram :groups chat-id] entry)]
      (config/write-config! updated)
      {:registered? true
       :already-registered? false
       :chat-id chat-id
       :cfg (assoc-in cfg [:telegram :groups chat-id] entry)})))

(defn welcome-message
  "Whimsical, concise hello sent once when Theseus auto-registers a group,
   supergroup, or channel where it was added as admin."
  [{:keys [chat-title chat-type]}]
  (let [kind (if (= "channel" chat-type) "channel" "group")
        title (some-> chat-title str str/trim not-empty)]
    (if title
      (str "Hey — got the admin keys to " kind " \"" title "\". Registered and all ears; drop a note whenever you want me to jump in.")
      (str "Hey — got the admin keys to this " kind ". Registered and all ears; drop a note whenever you want me to jump in."))))

(defn- configured-operator-ids [cfg]
  (->> (concat (get-in cfg [:telegram :allowed-user-ids])
               (get-in cfg [:telegram :allowed-chat-ids]))
       (filter some?)
       distinct
       vec))

(defn- safe-get-chat-member [get-chat-member-fn chat-id user-id]
  (try (get-chat-member-fn chat-id user-id)
       (catch Exception e
         (recovered/report! :bb-agent.telegram-auto-register/maybe-register-on-message! e)
         nil)))

(defn handle-my-chat-member!
  "Process a Telegram `my_chat_member` update. Auto-registers the chat when an
   existing authorized user adds/promotes the bot as admin."
  [cfg my-chat-member]
  (if-not (eligible-admin-event? cfg my-chat-member)
    {:registered? false :already-registered? false :cfg cfg}
    (assoc (register-chat! cfg (get-in my-chat-member [:chat :id]))
           :chat-title (get-in my-chat-member [:chat :title])
           :chat-type (get-in my-chat-member [:chat :type]))))

(defn maybe-register-on-message-detail!
  "Fallback for groups/channels where the bot was ALREADY added as admin before
   `my_chat_member` tracking was enabled. Covers:
   1. Messages from an existing authorized user (verifies bot is admin).
   2. Telegram channel posts (`channel_post`, `:from` nil) and anonymous group
      admin posts (`sender_chat == chat.id`): verifies BOTH the bot AND at
      least one configured operator are admins of the chat.
   Returns {:registered? bool :chat-id id :chat-title s :chat-type s :cfg cfg*}."
  [cfg bot message get-chat-member-fn]
  (let [chat-id (get-in message [:chat :id])
        chat-title (get-in message [:chat :title])
        chat-type (get-in message [:chat :type])
        actor-id (get-in message [:from :id])
        anon-or-channel? (group/channel-or-anon-admin? message)
        actor-bot? (and (true? (get-in message [:from :is_bot]))
                        (not anon-or-channel?))
        bot-id (:id bot)
        unregistered? (and chat-id bot-id
                           (group/group-chat? message)
                           (nil? (group/group-config cfg chat-id))
                           (not actor-bot?))
        direct-user? (and unregistered? (existing-user? cfg actor-id))
        channel-check? (and unregistered? anon-or-channel? (seq (configured-operator-ids cfg)))]
    (if (or direct-user? channel-check?)
      (let [bot-member (safe-get-chat-member get-chat-member-fn chat-id bot-id)
            bot-admin? (admin-status? (:status bot-member))
            op-verified? (or direct-user?
                             (boolean
                              (some #(admin-status?
                                      (:status (safe-get-chat-member get-chat-member-fn chat-id %)))
                                    (configured-operator-ids cfg))))]
        (if (and bot-admin? op-verified?)
          (assoc (register-chat! cfg chat-id)
                 :chat-title chat-title
                 :chat-type chat-type)
          {:registered? false :already-registered? false :cfg cfg}))
      {:registered? false :already-registered? false :cfg cfg})))

(defn maybe-register-on-message!
  "Backward-compatible wrapper around `maybe-register-on-message-detail!`
   returning the (possibly updated) cfg."
  [cfg bot message get-chat-member-fn]
  (:cfg (maybe-register-on-message-detail! cfg bot message get-chat-member-fn)))
