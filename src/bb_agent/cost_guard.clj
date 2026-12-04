(ns bb-agent.cost-guard
  "Real-time Cost Guard & Token Budget Gate (v1.32.0, ADR 0048).

   Aggregates rolling 24h daily and per-session USD spend from `state/usage.edn`
   (preserving TYSA honesty: unpriced tokens are tracked separately rather than
   fabricated as $0.00), evaluates configurable warn/halt thresholds, and gates
   runaway unattended turns cleanly."
  (:require [bb-agent.usage :as usage])
  (:import (java.time Instant)))

(def default-warn-pct 0.75)
(def ^:private day-ms (* 24 3600 1000))

(defn- event-ms [ev]
  (when-let [ts (or (:timestamp ev) (:at ev))]
    (try
      (.toEpochMilli (Instant/parse (str ts)))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "[cost-guard] unparseable timestamp: " (.getMessage e))))
        nil))))

(defn- event-usd [ev]
  (let [c (or (:cost/usd ev) (:cost/estimated-usd ev))]
    (when (and (number? c) (pos? (double c)))
      (double c))))

(defn summarize-spend
  "Aggregate daily (rolling 24h) and optional per-session spend from `events`."
  ([events] (summarize-spend events {}))
  ([events {:keys [session-id now-ms]
            :or {now-ms (System/currentTimeMillis)}}]
   (let [cutoff (- (long now-ms) day-ms)]
     (reduce
      (fn [acc ev]
        (if-not (= :turn (:usage/event ev))
          acc
          (let [ms (event-ms ev)
                in-day? (or (nil? ms) (>= ms cutoff))
                in-sess? (and session-id (= (str session-id) (str (:session/id ev))))
                usd (event-usd ev)
                toks (long (or (:tokens/total ev) 0))]
            (cond-> acc
              (and in-day? usd) (update :daily-usd + usd)
              (and in-day? (nil? usd)) (update :daily-unpriced-tokens + toks)
              in-day? (update :daily-turns inc)
              (and in-sess? usd) (update :session-usd + usd)
              (and in-sess? (nil? usd)) (update :session-unpriced-tokens + toks)
              in-sess? (update :session-turns inc)))))
      {:daily-usd 0.0
       :daily-turns 0
       :daily-unpriced-tokens 0
       :session-usd 0.0
       :session-turns 0
       :session-unpriced-tokens 0}
      events))))

(defn evaluate
  "Evaluate current spend against optional `:cost-guard/daily-usd` and
   `:cost-guard/session-usd` caps. Returns {:status :ok|:warn|:halt ...}."
  ([] (evaluate {}))
  ([cfg]
   (let [sid (:session/id cfg)
         now-ms (long (or (:now-ms cfg) (System/currentTimeMillis)))
         warn-pct (double (or (:cost-guard/warn-pct cfg) default-warn-pct))
         daily-cap (when (and (number? (:cost-guard/daily-usd cfg))
                              (pos? (double (:cost-guard/daily-usd cfg))))
                     (double (:cost-guard/daily-usd cfg)))
         sess-cap (when (and (number? (:cost-guard/session-usd cfg))
                             (pos? (double (:cost-guard/session-usd cfg))))
                    (double (:cost-guard/session-usd cfg)))
         spend (summarize-spend (usage/load-events) {:session-id sid :now-ms now-ms})
         daily-ratio (when daily-cap (/ (:daily-usd spend) daily-cap))
         sess-ratio (when sess-cap (/ (:session-usd spend) sess-cap))
         max-ratio (apply max 0.0 (keep identity [daily-ratio sess-ratio]))
         status (cond
                  (:cost-guard/override? cfg) :ok
                  (>= max-ratio 1.0) :halt
                  (>= max-ratio warn-pct) :warn
                  :else :ok)
         reason (case status
                  :halt (format "Cost Guard budget exceeded (daily $%.2f%s, session $%.2f%s). Pass :cost-guard/override? true to continue."
                                (:daily-usd spend)
                                (if daily-cap (format "/$%.2f" daily-cap) "")
                                (:session-usd spend)
                                (if sess-cap (format "/$%.2f" sess-cap) ""))
                  :warn (format "Cost Guard warning: %.0f%% of configured budget consumed (daily $%.2f)."
                                (* 100.0 max-ratio) (:daily-usd spend))
                  nil)]
     (assoc spend
            :status status
            :daily-cap-usd daily-cap
            :session-cap-usd sess-cap
            :utilization max-ratio
            :reason reason))))

(defn format-report [evald]
  (let [icon (case (:status evald) :halt "🛑" :warn "⚠️" "✅")]
    (str icon " **Cost Guard** (`" (name (:status evald)) "`) — "
         (format "24h: $%.4f (%d turns, %d unpriced tok)"
                 (double (:daily-usd evald))
                 (long (:daily-turns evald))
                 (long (:daily-unpriced-tokens evald)))
         (when (:daily-cap-usd evald)
           (format " / cap $%.2f" (double (:daily-cap-usd evald))))
         (when (pos? (long (:session-turns evald)))
           (format " | session: $%.4f (%d turns)"
                   (double (:session-usd evald))
                   (long (:session-turns evald)))))))

(defn -main [& _]
  (println (format-report (evaluate {}))))
