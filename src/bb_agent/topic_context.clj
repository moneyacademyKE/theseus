(ns bb-agent.topic-context
  "The harness-written `## TELEGRAM TOPIC (harness)` block and the topic-scoping
   prefix for session recall.

   `20-owner.md` states the discipline: one topic, one concern - never drag
   another project's context into a topic session. A prose rule is not a guard,
   so this namespace makes the rule mechanical in two places: the turn's own
   topic is named in the prompt, so the boundary is visible instead of
   remembered, and `session_search` defaults to the calling topic's own
   transcripts.")

(def ^:private topic-session-re #"telegram--(-?\d+)-topic-(\d+)(?:-.*)?$")

(defn topic-prefix
  "The `telegram--<chat>-topic-<n>` prefix of a topic session id, or nil for
   every other kind of session (CLI, web, DMs, plain group sessions)."
  [session-id]
  (when (string? session-id)
    (when-let [[_ chat topic] (re-matches topic-session-re session-id)]
      (str "telegram--" chat "-topic-" topic))))

(defn topic-block
  "Prompt section naming this session's Telegram topic; nil elsewhere, so a
   non-topic session pays nothing."
  [session-id]
  (when-let [_ (topic-prefix session-id)]
    (let [[_ chat topic] (re-matches topic-session-re session-id)]
      (str "## TELEGRAM TOPIC (harness)\n"
           "Chat " chat ", topic " topic " - session " session-id " is this topic and nothing else.\n"
           "One topic, one concern: do not pull another project's or another topic's context in "
           "here, and do not carry this topic's work into another. If a request belongs to a "
           "different topic, say which topic it belongs to and stop.\n"
           "Topic-scoped recall: session_search defaults to prefix " (topic-prefix session-id)
           " - pass :session_prefix explicitly to search wider."))))
