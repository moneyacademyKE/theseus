(ns bb-agent.taste-loop
  "Closed-loop Taste Compliance Telemetry & Human-Session Backfill (v2.2.0, ADR 0203).

   Closes the open loop between `taste/pack-context` (injection) and actual
   assistant replies:
   1. `automated-session?` keeps cron/subagent/RSI prompts from poisoning operator taste.
   2. `observe-output!` scores live `:assistant/final` replies against task-eligible
      learned taste rules (`<1 ms`, zero LLM calls) and persists per-rule compliance
      counts into `<home>/state/taste.edn` under `:compliance`.
   3. `backfill-from-sessions!` trains `taste.edn` offline from human interactive
      sessions (`telegram-*`, `cli-*`, `repl-*`) with `--dry-run` support."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.taste :as taste]
            [bb-agent.taste-recall :as recall]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private automated-prefixes
  #{"rsi-" "subagent-" "cron-" "schedule-" "brief-" "scout-" "goal-" "hourly-"})

(defn automated-session?
  "True when `session-id` (or session filename) belongs to an automated/non-human
   harness job whose prompts must never pollute operator taste."
  [session-id]
  (let [s (str/lower-case (str (or session-id "")))]
    (boolean (some #(str/starts-with? s %) automated-prefixes))))

(defn- human-session-file? [path]
  (let [nm (str/lower-case (str (fs/file-name path)))]
    (and (not (automated-session? nm))
         (or (str/starts-with? nm "telegram-")
             (str/starts-with? nm "cli-")
             (str/starts-with? nm "repl-")))))

(defn- update-compliance-map [comp-map score-res now-ms]
  (let [base (merge {:scored-turns 0 :clean-turns 0 :violation-turns 0 :by-rule {}}
                    (when (map? comp-map) comp-map))
        violated-ids (set (map :rule-id (:violations score-res)))
        eligible-ids (distinct (concat (map :rule-id (:eligible score-res)) violated-ids))
        clean? (boolean (:passed? score-res))
        by-rule* (reduce (fn [acc rid]
                           (let [prev (get acc rid {:checked 0 :violations 0})
                                 hit? (contains? violated-ids rid)]
                             (assoc acc rid
                                    (cond-> (update prev :checked (fnil inc 0))
                                      hit? (-> (update :violations (fnil inc 0))
                                               (assoc :last-violation-ms now-ms))))))
                         (:by-rule base)
                         eligible-ids)]
    (-> base
        (update :scored-turns (fnil inc 0))
        (update (if clean? :clean-turns :violation-turns) (fnil inc 0))
        (assoc :by-rule by-rule* :updated/at-ms now-ms))))

(defn- persist-compliance! [score-res now-ms]
  (let [sp (str (fs/path (config/home) "state" "taste.edn"))
        lp (str sp ".lock")]
    (fs/create-dirs (fs/parent sp))
    (aio/with-file-lock lp
      (fn []
        (let [cur (taste/load-store)
              nxt (update cur :compliance update-compliance-map score-res now-ms)]
          (aio/write-private-file! sp (pr-str nxt))
          (:compliance nxt))))))

(defn observe-output!
  "Score `reply-text` against task-eligible active taste rules for `prompt`.
   When at least one rule matched the task, atomically updates `:compliance`
   telemetry inside `state/taste.edn` (unless `:persist? false`)."
  [{:keys [prompt reply-text domain now-ms persist?]
    :or {now-ms (System/currentTimeMillis) persist? true}}]
  (let [q (str/trim (str (or prompt "")))
        body (str (or reply-text ""))]
    (if (or (str/blank? q) (str/blank? body))
      {:scored? false :checked-rules 0 :violations []}
      (let [res (taste/score-output body {:query q :domain domain})]
        (if (and (number? (:score res)) (pos? (long (or (:checked-rules res) 0))))
          (do
            (when persist? (persist-compliance! res (long now-ms)))
            (assoc res :scored? true))
          (assoc res :scored? false))))))

(defn maybe-observe-output!
  "Fail-open live hook for `autonomy_wiring/on-turn-finished!`."
  [prompt reply-text cfg persist?]
  (when-not (or (:session/shared? cfg) (automated-session? (:session/id cfg)))
    (try
      (observe-output! {:prompt prompt :reply-text reply-text :persist? (boolean persist?)})
      (catch Throwable t
        (binding [*out* *err*]
          (println (str "[autonomy:taste-compliance] " (.getMessage t))))
        nil))))

(defn compliance-report
  "Return structured taste compliance metrics from `state/taste.edn`."
  []
  (let [st (taste/load-store)
        c (merge {:scored-turns 0 :clean-turns 0 :violation-turns 0 :by-rule {}}
                 (when (map? (:compliance st)) (:compliance st)))
        scored (long (:scored-turns c))
        clean (long (:clean-turns c))
        rate (when (pos? scored) (/ (double clean) (double scored)))
        rules (:rules st)
        worst (->> (:by-rule c)
                   (filter (fn [[_ m]] (pos? (long (or (:violations m) 0)))))
                   (map (fn [[rid {:keys [checked violations last-violation-ms]}]]
                          {:rule-id rid
                           :rule (get-in rules [rid :rule])
                           :checked (long (or checked 0))
                           :violations (long (or violations 0))
                           :last-violation-ms last-violation-ms}))
                   (sort-by (juxt (comp - :violations) :rule-id))
                   (take 10)
                   vec)]
    {:scored-turns scored
     :clean-turns clean
     :violation-turns (long (:violation-turns c))
     :compliance-rate rate
     :worst-violated worst}))

(defn format-compliance []
  (let [{:keys [scored-turns clean-turns violation-turns compliance-rate worst-violated]}
        (compliance-report)]
    (if (zero? scored-turns)
      "Taste Compliance: 0 scored turns yet."
      (str (format "Taste Compliance: %.1f%% (%d/%d clean, %d violated)"
                   (* 100.0 (double compliance-rate)) clean-turns scored-turns violation-turns)
           (when (seq worst-violated)
             (str "\nTop violated rules:\n"
                  (str/join "\n"
                            (map (fn [{:keys [rule-id rule checked violations]}]
                                   (format "- %s (%d/%d violated): %s"
                                           rule-id violations checked (or rule "(deleted)")))
                                 worst-violated))))))))

(defn backfill-from-sessions!
  "Mine operator taste signals from human interactive sessions under `sessions-dir`
   (default `<home>/state/sessions`), skipping automated cron/RSI/subagent logs.
   Idempotent via `taste/record!` deduplication; supports `:dry-run? true`."
  ([] (backfill-from-sessions! {}))
  ([{:keys [sessions-dir dry-run?]}]
   (let [dir (str (or sessions-dir (fs/path (config/home) "state" "sessions")))
         files (if (fs/directory? dir)
                 (->> (fs/glob dir "*.edn") (filter human-session-file?) (map str) sort vec)
                 [])
         acc (reduce (fn [st f]
                       (try
                         (let [raw (edn/read-string (slurp f))
                               turns (cond (vector? raw) raw
                                           (map? raw) (or (:turns raw) (:history raw) [])
                                           :else [])
                               valid (filter map? turns)
                               sigs (mapcat #(taste/extract-taste-signals (:user/input %)) valid)]
                           (-> st
                               (update :files-scanned inc)
                               (update :turns-scanned + (count valid))
                               (update :signals into sigs)))
                         (catch Exception _ st)))
                     {:files-scanned 0 :turns-scanned 0 :signals []}
                     files)
         sigs (:signals acc)
         recorded (when-not dry-run? (mapv taste/record! sigs))
         unique-keys (set (map (fn [{:keys [polarity rule]}] [polarity (str/lower-case (str rule))]) sigs))]
     {:files-scanned (:files-scanned acc)
      :turns-scanned (:turns-scanned acc)
      :signals-extracted (count sigs)
      :unique-rules (count unique-keys)
      :recorded-count (count (or recorded []))
      :dry-run? (boolean dry-run?)})))

(defn taste-drift-opportunities
  "Pure: convert a `compliance-report` map into `:taste-drift` RSI opportunities
   (ADR 0206). Flags aggregate compliance drops (< 85% over >= 5 scored turns)
   and any individual taste rule violated >= 2 times."
  ([report] (taste-drift-opportunities report {}))
  ([report {:keys [min-scored max-violation-rate min-rule-violations]
            :or {min-scored 5 max-violation-rate 0.15 min-rule-violations 2}}]
   (if-not (map? report)
     []
     (let [scored (long (or (:scored-turns report) 0))
           viols (long (or (:violation-turns report) 0))
           rate (when (pos? scored) (/ (double viols) (double scored)))
           agg-op (when (and (>= scored (long min-scored))
                             rate (>= rate (double max-violation-rate)))
                    {:kind :taste-drift
                     :scope :aggregate
                     :scored-turns scored
                     :violation-turns viols
                     :detail (format "taste compliance dropped to %.0f%% (%d/%d replies violated learned rules)"
                                     (* 100.0 (- 1.0 rate)) viols scored)
                     :suggestion (format "taste-drift: aggregate reply violations at %.0f%% (%d/%d turns) — run `bb taste compliance` and tighten high-drift rules"
                                         (* 100.0 rate) viols scored)})
           rule-ops (->> (:worst-violated report)
                         (filter #(>= (long (or (:violations %) 0)) (long min-rule-violations)))
                         (take 5)
                         (mapv (fn [{:keys [rule-id rule checked violations]}]
                                 {:kind :taste-drift
                                  :scope :rule
                                  :rule-id rule-id
                                  :violations violations
                                  :checked checked
                                  :detail (format "taste rule %s violated %d/%d times (%s)"
                                                  rule-id violations checked (or rule "(deleted)"))
                                  :suggestion (format "taste-drift: rule %s violated %d/%d times (%s) — add bad exemplar or sharpen recall cues"
                                                      rule-id violations checked (or rule "(deleted)"))})))]
       (vec (concat (when agg-op [agg-op]) rule-ops))))))

(defn prune-stale!
  "Prune unpinned taste rules whose time-decayed `effective-confidence` fell
   below `min-effective` (default 0.25). Pinned rules are never pruned.
   Supports `:dry-run? true` and explicit `:now-ms`."
  ([] (prune-stale! {}))
  ([{:keys [min-effective dry-run? now-ms]}]
   (let [floor (double (or min-effective 0.25))
         now (long (or now-ms (System/currentTimeMillis)))
         active (remove :superseded-by (vals (:rules (taste/load-store))))
         stale (->> active
                    (filter (fn [r]
                              (and (not (:pinned? r))
                                   (< (recall/effective-confidence r now) floor))))
                    (sort-by :id)
                    vec)]
     (when-not dry-run?
       (doseq [r stale]
         (taste/forget! (:id r) {:force? false})))
     {:checked (count active)
      :stale-count (count stale)
      :pruned-count (if dry-run? 0 (count stale))
      :pruned-ids (mapv :id stale)
      :min-effective floor
      :dry-run? (boolean dry-run?)})))
