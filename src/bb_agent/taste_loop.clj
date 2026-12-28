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
            [bb-agent.session :as session]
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
        matched-ids (set (map :rule-id (:matched-prefers score-res)))
        eligible-ids (distinct (concat (map :rule-id (:eligible score-res)) violated-ids matched-ids))
        clean? (boolean (:passed? score-res))
        by-rule* (reduce (fn [acc rid]
                           (let [prev (get acc rid {:checked 0 :violations 0 :matched 0})
                                 hit? (contains? violated-ids rid)
                                 pref? (and clean? (contains? matched-ids rid))]
                             (assoc acc rid
                                    (cond-> (update prev :checked (fnil inc 0))
                                      pref? (update :matched (fnil inc 0))
                                      hit? (-> (update :violations (fnil inc 0))
                                               (assoc :last-violation-ms now-ms))))))
                         (:by-rule base)
                         eligible-ids)]
    (-> base
        (update :scored-turns (fnil inc 0))
        (update (if clean? :clean-turns :violation-turns) (fnil inc 0))
        (assoc :by-rule by-rule* :updated/at-ms now-ms))))

(defn extract-violation-snippet
  "Pure: extract a concise, secret-redacted offending sentence/line (6..140 chars)
   from `reply-text` containing `term`, or nil when none qualifies (ADR 0211)."
  [reply-text term]
  (when (and (string? reply-text) (string? term) (not (str/blank? term)))
    (when-let [line (->> (str/split reply-text #"[\r\n]+|(?<=[.!?])\s+")
                         (map str/trim)
                         (remove str/blank?)
                         (filter #(recall/term-present? % term))
                         first)]
      (let [clean (-> (session/redact-secrets line)
                      (str/replace #"\s+" " ")
                      str/trim)
            clipped (if (> (count clean) 140) (str (subs clean 0 139) "…") clean)]
        (when (>= (count clipped) 6) clipped)))))

(defn- attach-exemplars [rules side entries reply-text]
  (reduce (fn [acc {:keys [rule-id term]}]
            (if-let [r (get acc rule-id)]
              (if-let [snip (extract-violation-snippet reply-text term)]
                (let [prev (vec (get-in r [:examples side]))
                      next-ex (->> (conj prev snip) distinct (take 3) vec)]
                  (assoc-in acc [rule-id :examples side] next-ex))
                acc)
              acc))
          rules
          entries))

(defn- persist-compliance! [score-res reply-text now-ms]
  (let [sp (str (fs/path (config/home) "state" "taste.edn"))
        lp (str sp ".lock")]
    (fs/create-dirs (fs/parent sp))
    (aio/with-file-lock lp
      (fn []
        (let [cur (taste/load-store)
              nxt (-> cur
                      (update :compliance update-compliance-map score-res now-ms)
                      (cond-> (seq (:violations score-res))
                        (update :rules attach-exemplars :bad (:violations score-res) reply-text))
                      (cond-> (and (:passed? score-res) (seq (:matched-prefers score-res)))
                        (update :rules attach-exemplars :good (:matched-prefers score-res) reply-text)))]
          (aio/write-private-file! sp (pr-str nxt))
          (:compliance nxt))))))

(defn observe-output!
  "Score `reply-text` against task-eligible active taste rules for `prompt`.
   When at least one rule matched the task, atomically updates `:compliance`
   telemetry and captures redacted `:bad` exemplars inside `state/taste.edn`."
  [{:keys [prompt reply-text domain now-ms persist?]
    :or {now-ms (System/currentTimeMillis) persist? true}}]
  (let [q (str/trim (str (or prompt "")))
        body (str (or reply-text ""))]
    (if (or (str/blank? q) (str/blank? body))
      {:scored? false :checked-rules 0 :violations []}
      (let [res (taste/score-output body {:query q :domain domain})]
        (if (and (number? (:score res)) (pos? (long (or (:checked-rules res) 0))))
          (do
            (when persist? (persist-compliance! res body (long now-ms)))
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
                   vec)
        active-rules (remove :superseded-by (vals rules))
        cov {:rules-with-good (count (filter #(seq (get-in % [:examples :good])) active-rules))
             :rules-with-bad (count (filter #(seq (get-in % [:examples :bad])) active-rules))
             :contrastive-pairs (count (filter #(and (seq (get-in % [:examples :good]))
                                                     (seq (get-in % [:examples :bad])))
                                               active-rules))}]
    {:scored-turns scored
     :clean-turns clean
     :violation-turns (long (:violation-turns c))
     :compliance-rate rate
     :exemplar-coverage cov
     :worst-violated worst}))

(defn format-compliance []
  (let [{:keys [scored-turns clean-turns violation-turns compliance-rate exemplar-coverage worst-violated]}
        (compliance-report)
        {:keys [rules-with-good rules-with-bad contrastive-pairs]} exemplar-coverage]
    (if (zero? scored-turns)
      "Taste Compliance: 0 scored turns yet."
      (str (format "Taste Compliance: %.1f%% (%d/%d clean, %d violated) | Exemplars: %d good, %d bad, %d paired"
                   (* 100.0 (double compliance-rate)) clean-turns scored-turns violation-turns
                   (long (or rules-with-good 0)) (long (or rules-with-bad 0)) (long (or contrastive-pairs 0)))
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

(def ^:private hold-confidence
  "Confidence a held rule is demoted to: below `taste/default-min-confidence` (0.6) so
   it is never packed into a prompt, high enough that `bb taste list` still shows it."
  0.35)

(defn- mutate-store!
  "Locked read-modify-write of `state/taste.edn`, matching the atomicity of
   `taste/record!` for the hold/release paths that live in this namespace."
  [f]
  (let [sp (str (fs/path (config/home) "state" "taste.edn"))]
    (fs/create-dirs (fs/parent sp))
    (aio/with-file-lock (str sp ".lock")
      (fn []
        (let [nxt (f (taste/load-store))]
          (aio/write-private-file! sp (pr-str nxt))
          nxt)))))

(defn held?
  "True when `rule` is on hold — recorded and inspectable, but not recall-eligible."
  [rule]
  (boolean (:held? rule)))

(defn hold!
  "Put a taste rule on hold: keep the record, demote `:confidence` below the packing
   floor, and remember the prior value so `release!` restores it. Pinned rules are
   never held; a held rule is inert, never deleted. Re-asserting the preference via
   `taste/record!` clears the hold."
  ([id] (hold! id {}))
  ([id {:keys [reason]}]
   (let [rid (str id) out (volatile! nil)]
     (mutate-store!
      (fn [st]
        (if-let [r (get-in st [:rules rid])]
          (cond
            (:pinned? r) (do (vreset! out {:held? false :id rid :reason :pinned}) st)
            (:held? r) (do (vreset! out {:held? false :id rid :reason :already-held}) st)
            :else
            (let [now (System/currentTimeMillis)
                  prior (double (or (:confidence r) 0.0))
                  ceiling (min prior hold-confidence)
                  why (or reason :misleading)]
              (vreset! out {:held? true :id rid :prior-confidence prior
                            :confidence ceiling :reason why})
              (assoc-in st [:rules rid]
                        (assoc r :confidence ceiling :held? true :held/at-ms now
                                 :held/prior-confidence prior :held/reason why
                                 :updated/at-ms now))))
          (do (vreset! out {:held? false :id rid :reason :not-found}) st))))
     @out)))

(defn release!
  "Take a rule off hold, restoring the confidence it carried when it was held."
  ([id] (release! id {}))
  ([id _opts]
   (let [rid (str id) out (volatile! nil)]
     (mutate-store!
      (fn [st]
        (if-let [r (get-in st [:rules rid])]
          (if (:held? r)
            (let [restored (double (or (:held/prior-confidence r) (:confidence r)))]
              (vreset! out {:released? true :id rid :confidence restored})
              (assoc-in st [:rules rid]
                        (-> r
                            (dissoc :held? :held/at-ms :held/prior-confidence :held/reason)
                            (assoc :confidence restored
                                   :updated/at-ms (System/currentTimeMillis)))))
            (do (vreset! out {:released? false :id rid :reason :not-held}) st))
          (do (vreset! out {:released? false :id rid :reason :not-found}) st))))
     @out)))

(defn hold-misleading!
  "Hold every active taste rule whose recorded compliance violations reached
   `min-violations` (default 2). A rule on hold keeps its record and history but is
   demoted below the packing floor, so a lesson that keeps failing stops being
   injected instead of being defended. Pinned rules are never held; nothing is
   deleted (`taste/release!` restores the pre-hold confidence). `:dry-run? true`
   reports the targets and changes nothing."
  ([] (hold-misleading! {}))
  ([{:keys [min-violations dry-run?] :or {min-violations 2}}]
   (let [floor (long min-violations)
         report (compliance-report)
         st (taste/load-store)
         targets (->> (:worst-violated report)
                      (filter #(>= (long (or (:violations %) 0)) floor))
                      (filter (fn [{:keys [rule-id]}]
                                (let [r (get-in st [:rules (str rule-id)])]
                                  (and r (nil? (:superseded-by r))
                                       (not (:pinned? r)) (not (:held? r))))))
                      (mapv :rule-id))
         applied (when-not dry-run?
                   (mapv #(hold! % {:reason :compliance-violations}) targets))]
     {:checked (count (:worst-violated report))
      :held-count (if dry-run? 0 (count (filter :held? applied)))
      :held-ids targets
      :min-violations floor
      :dry-run? (boolean dry-run?)})))

(defn knowledge-path []
  (str (fs/path (config/home) "brain" "knowledge" "learned-taste-profile.md")))

(defn- format-rule-md [r now-ms]
  (let [eff (recall/effective-confidence r now-ms)
        good (get-in r [:examples :good])
        bad (get-in r [:examples :bad])]
    (str "- **" (str/upper-case (name (:polarity r))) "** (`" (:id r) "`, eff=" (format "%.2f" eff)
         ", x" (long (or (:reinforcements r) 1)) (when (:pinned? r) ", PIN") "): " (:rule r)
         (when (seq good) (str "\n  - Good: " (str/join " | " (map pr-str good))))
         (when (seq bad) (str "\n  - Avoid: " (str/join " | " (map pr-str bad)))))))

(defn sync-knowledge!
  "Render active learned taste rules + contrastive exemplars + live compliance
   summary to `brain/knowledge/learned-taste-profile.md` (ADR 0211)."
  ([] (sync-knowledge! {}))
  ([{:keys [now-ms]}]
   (let [now (long (or now-ms (System/currentTimeMillis)))
         rules (taste/list-rules {:now-ms now})
         by-dom (group-by :domain rules)
         dom-order (filter #(seq (get by-dom %)) [:code :prose :ui :ops :general])
         p (knowledge-path)]
     (fs/create-dirs (fs/parent p))
     (spit p
           (str "# Learned Taste Profile\n\n"
                "Keywords: taste, preferences, rubric, exemplars, style, compliance\n\n"
                "Auto-generated by `bb taste sync` (ADR 0211) from canonical `state/taste.edn`.\n\n"
                "## Compliance\n\n" (format-compliance) "\n\n"
                (if (empty? rules)
                  "_No active taste rules learned yet._\n"
                  (str/join "\n\n"
                            (map (fn [d]
                                   (str "## Domain: `" (name d) "`\n\n"
                                        (str/join "\n" (map #(format-rule-md % now) (get by-dom d)))))
                                 dom-order)))
                "\n"))
     {:path p :count (count rules)})))
