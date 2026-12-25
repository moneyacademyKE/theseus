(ns bb-agent.stats
  "Operational stats from ledgers that already exist on disk (audit F5).
   No new infra, no daemon: reads usage events and the outbox, and returns
   one plain map. `bb stats` prints it."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.usage :as usage]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- outbox-dir []
  (fs/path (config/home) "state" "outbox"))

(defn outbox-summary []
  (let [root (outbox-dir)
        pending (if (fs/exists? root) (count (fs/glob (str root) "*.edn")) 0)
        dead-root (fs/path root "dead")
        dead (if (fs/exists? dead-root) (count (fs/glob (str dead-root) "*.edn")) 0)]
    {:outbox/pending pending :outbox/dead dead}))

(defn summary []
  {:usage (usage/report)
   :outbox (outbox-summary)})

(defn print-summary!
  "Human one-screen rendering of `summary`. Returns nil."
  []
  (let [{:keys [usage outbox]} (summary)]
    (println "== Theseus stats ==")
    (println (str "home:       " (config/home)))
    ;; The dollar figure names its own coverage. Before 2026-11-03 this printed
    ;; `$0.0000 est` for 34.5M tokens across 773 events whose provider has no
    ;; catalog entry — 773 zeros summed into a confident number. Now an unpriced
    ;; ledger says `unpriced` and names the providers; a partly priced one says
    ;; how much of it is priced. Report only, exit 0: a measurement with a named
    ;; evidence class, not a gate.
    (println (format "usage:      %d events, %d tokens, %s"
                     (:usage/events usage) (:tokens/total usage)
                     (let [est (:cost/estimate-usd usage)
                           unpriced (or (:cost/unpriced-events usage) 0)]
                       (cond
                         (nil? est)
                         (str "unpriced — no catalog entry for "
                              (if (seq (:cost/unpriced-providers usage))
                                (str/join ", " (:cost/unpriced-providers usage))
                                "any provider")
                              " (not $0: the cost is unknown)")

                         (zero? unpriced)
                         (format "$%.4f est" est)

                         :else
                         (format "$%.4f est over %d priced event(s); %d unpriced (%s)"
                                 est (:cost/priced-events usage) unpriced
                                 (str/join ", " (:cost/unpriced-providers usage)))))))
    (println (format "outbox:     %d pending, %d dead-lettered"
                     (:outbox/pending outbox) (:outbox/dead outbox)))))

(defn- percentile [sorted-xs p]
  (when (seq sorted-xs)
    (let [idx (min (dec (count sorted-xs))
                   (max 0 (long (Math/floor (* p (dec (count sorted-xs)))))))]
      (nth sorted-xs idx))))

(defn speed-summary
  "Summarize turn efficiency across recent Telegram session logs:
   median/p90 tool calls, error ratio, run_workflow adoption, and guard halts."
  ([] (speed-summary 10))
  ([max-sessions]
   (let [sess-dir (fs/path (config/home) "state" "sessions")
         files (when (fs/directory? sess-dir)
                 (->> (fs/glob (str sess-dir) "telegram-*.edn")
                      (sort-by #(fs/last-modified-time %) #(compare %2 %1))
                      (take (max 1 (long max-sessions)))))
         turns (mapcat (fn [f]
                         (try
                           (let [v (edn/read-string (slurp (str f)))]
                             (when (vector? v) v))
                           (catch Exception _ nil)))
                       files)
         tool-counts (sort (map #(count (:tool/results %)) turns))
         total-tools (reduce + 0 tool-counts)
         total-errs (reduce + 0 (map (fn [t] (count (filter #(= :error (:status %)) (:tool/results t)))) turns))
         wf-turns (count (filter (fn [t] (some #(= "run_workflow" (:tool/name %)) (:tool/results t))) turns))
         timed-out (count (filter :turn/timed-out? turns))
         prog-halted (count (filter :turn/progress-halted? turns))
         prefix-changes (reduce + 0 (map #(long (or (:cache/prefix-changes %) 0)) turns))
         startups (sort (keep :turn/startup-ms turns))]
     {:sessions (count files)
      :turns (count turns)
      :tools/total total-tools
      :tools/median (or (percentile tool-counts 0.5) 0)
      :tools/p90 (or (percentile tool-counts 0.9) 0)
      :errors/pct (if (pos? total-tools) (* 100.0 (/ (double total-errs) (double total-tools))) 0.0)
      :workflow/turns wf-turns
      :halts/timed-out timed-out
      :halts/progress-guard prog-halted
      :cache/prefix-changes prefix-changes
      :startup/median-ms (or (percentile startups 0.5) 0)})))

(defn print-speed-summary!
  "Print a one-screen turn efficiency scorecard from recent Telegram sessions."
  ([] (print-speed-summary! 10))
  ([max-sessions]
   (let [s (speed-summary max-sessions)]
     (println "== Theseus Turn Speed Scorecard ==")
     (println (format "sampled:    %d turns across %d recent Telegram session(s)" (:turns s) (:sessions s)))
     (println (format "tools/turn: median=%d, p90=%d (total=%d, errors=%.1f%%)"
                      (:tools/median s) (:tools/p90 s) (:tools/total s) (:errors/pct s)))
     (println (format "codemode:   %d/%d turns used run_workflow" (:workflow/turns s) (:turns s)))
     (println (format "halts:      %d timed-out, %d progress-guard | cache prefix shifts: %d | startup median: %dms"
                      (:halts/timed-out s) (:halts/progress-guard s)
                      (:cache/prefix-changes s) (:startup/median-ms s))))))

(defn print-all!
  "Unified one-screen ops dashboard: usage, outbox, speed scorecard, and taste lint."
  []
  (print-summary!)
  (println)
  (print-speed-summary!)
  (when-let [lint-fn (requiring-resolve 'bb-agent.taste/lint-rules)]
    (let [tl (lint-fn)]
      (println (format "taste:      %d rule(s), %d dup(s), %d stale (%s)"
                       (:total tl) (count (:duplicates tl)) (count (:stale tl))
                       (if (:ok? tl) "OK" "NEEDS PRUNE"))))))
