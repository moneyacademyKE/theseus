(ns bb-agent.delivery-target
  "Where unattended lanes deliver. One place, config-overridable.

   Why this ns exists: each lane carried its own chat/thread literals, and
   when the old 'Theseus group' was deleted every one of them kept posting
   into a chat the bot can no longer see. The acks were refused with
   `chat not found` for ten days and 13 goals sat DELIVERY-BLIND, invisible
   precisely because the message that would have reported the problem was
   itself a delivery.

   The live targets below were verified 2026-12-11 by sendMessage followed
   by deleteMessage. sendChatAction is NOT a valid probe: it accepts any
   message_thread_id, so it reports OK for topics that do not exist.

   Override without touching code — config.edn:

     :delivery {:chat-id -1004253270604      ; every lane
                :thread-id 8                 ; nil/absent = General topic
                :briefs {:thread-id 8}}      ; one lane, most specific wins

   Absent config keeps the verified defaults, so a fresh install delivers
   somewhere real instead of failing silently."
  (:require [bb-agent.config :as config]))

(def ^:private default-chat-id -1004253270604)

(def ^:private lane-defaults
  "Verified per-lane topics in the live group. :thread-id nil means the
   group's General topic, which always resolves."
  {:briefs {:thread-id 8}   ; market briefs already deliver here hourly
   :rsi    {:thread-id nil} ; no RSI topic exists; General is honest
   :goals  {:thread-id nil}})

(defn target
  "Resolve {:chat-id :thread-id} for `lane`, most specific first:
   [:delivery <lane>] → [:delivery] → verified lane default. A nil
   :thread-id is meaningful — it addresses General, not 'unset'."
  ([lane] (target lane (config/load-config)))
  ([lane cfg]
   (let [global (get cfg :delivery)
         lane-cfg (merge global (get-in cfg [:delivery lane]))
         lane-default (get lane-defaults lane (:goals lane-defaults))]
     {:chat-id (or (:chat-id lane-cfg) default-chat-id)
      :thread-id (if (contains? lane-cfg :thread-id)
                   (:thread-id lane-cfg)
                   (:thread-id lane-default))})))
