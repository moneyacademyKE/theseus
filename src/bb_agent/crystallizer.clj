(ns bb-agent.crystallizer
  "Episodic Recovery Crystallizer (ADR 0200): captures verified [failure -> recovery]
   trajectories automatically inside `post-tool-pipeline`, stores PII-free recipes
   indexed by `action-receipts/failure-key` in `state/crystallized/recipes.edn`,
   and injects verified recovery hints live into future matching tool errors."
  (:require [babashka.fs :as fs]
            [bb-agent.action-receipts :as receipts]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.session :as session]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def ^:private max-recipes 100)
(def ^:private recovery-window-ms (* 5 60 1000))
(def ^:private retired-recovery-tools #{"launch_goal"})

;; ── Recovery-hint hygiene (class of defect: polluted hints) ───────────────
;; Live session logs surfaced two pollution shapes reaching the model:
;;   1. cross-project leakage — a hint citing an absolute path from another
;;      checkout (`/Users/moe/Projects/infered-local/...`,
;;      `/Users/moe/bloodbankai/...`) injected while running inside theseus;
;;   2. argument-less generic hints (`shell:`, `edit_file`, `read_file`, ...)
;;      carrying no target and accruing hundreds of fake wins.
;; One pair of pure predicates owns both, applied at injection (`lookup-hint`)
;; and at record time (`record-recovery!`) — the seam, not the symptom.

(def ^:private host-absolute-path-pattern
  "Absolute paths anchored at a host-owned root. Deliberately host-shaped: a
   relative path (`src/bb_agent/core.clj`) names a file in *whatever* workspace
   you are standing in and is never cross-project leakage."
  #"(?:^|[\s\"'()=:])(/(?:Users|home|opt|etc|tmp|var|private|root|mnt|srv|usr|Volumes)/[^\s\"'();,<>]*)")

(defn- under-prefix?
  "True when path `p` equals `prefix` or lies beneath it on a segment boundary
   (`/a/b` contains `/a/b/c` but not `/a/bc`)."
  [p prefix]
  (and (string? p) (string? prefix) (not= "" prefix)
       (or (= p prefix)
           (str/starts-with? p (str (str/replace prefix #"/+$" "") "/")))))

(defn out-of-scope-paths
  "Pure: distinct absolute paths cited by `text` that do not lie under `cwd`.
   Empty when `cwd` is nil/blank — without a workspace there is no scope to
   judge against, so nothing is filtered."
  [text cwd]
  (let [cwd (some-> cwd str str/trim not-empty)]
    (if (nil? cwd)
      []
      (let [root (str/replace cwd #"/+$" "")]
        (->> (re-seq host-absolute-path-pattern (str text))
             (map second)
             (remove #(under-prefix? % root))
             distinct
             vec)))))

(defn out-of-scope-hint?
  "Pure: true when `text` cites an absolute path outside the current workspace."
  [text cwd]
  (boolean (seq (out-of-scope-paths text cwd))))

(def ^:private targeted-hint-tools
  "Tools whose recovery hint is only meaningful with a concrete target argument."
  #{"shell" "read_file" "write_file" "edit_file" "clj_edit" "hashline_edit"
    "patch_file" "search" "repl_eval" "bb_eval" "run_workflow" "discover_tools"
    "repo_map" "spawn_subagent"})

(defn generic-hint?
  "Pure: true when `hint` is an argument-less generic summary — a bare tool name
   (`edit_file`), a tool name with a dangling colon (`shell:`), or blank. Such a
   hint carries no target and no actionable instruction."
  [hint]
  (let [h (some-> hint str str/trim)]
    (if (str/blank? h)
      true
      (let [tokens (str/split h #"\s+")
            head (str/replace (first tokens) #":$" "")
            target (str/trim (str/join " " (rest tokens)))]
        (and (contains? targeted-hint-tools head)
             (or (str/blank? target) (= \: (last h))))))))

;; Per-session last failure slot: {session-id {:tool s :failure/key k :at-ms ms}}
(defonce ^:private pending-failures (atom {}))

(defn store-path []
  (str (fs/path (config/home) "state" "crystallized" "recipes.edn")))

(defn knowledge-path []
  (str (fs/path (config/home) "brain" "knowledge" "crystallized-recoveries.md")))

(defn load-recipes
  "Load crystallized recovery recipes map `{failure-key -> recipe}`. Safe on missing/corrupt."
  []
  (let [p (store-path)]
    (if (fs/regular-file? p)
      (let [v (aio/read-edn-safe p {})]
        (if (map? v) v {}))
      {})))

(defn- prune-recipes [recipes]
  (if (<= (count recipes) max-recipes)
    recipes
    (->> recipes
         (sort-by (fn [[_ r]] [(- (long (or (:wins r) 0))) (- (long (or (:last-win-ms r) 0)))]))
         (take max-recipes)
         (into {}))))

(defn save-recipes! [recipes]
  (let [p (store-path)]
    (fs/create-dirs (fs/parent p))
    (aio/write-private-file! p (pr-str (prune-recipes recipes)))))

(defn summarize-recovery
  "Pure: build a concise, secret-redacted description of the winning recovery call."
  [tool-name args]
  (let [raw (case (str tool-name)
              "shell" (str "shell: " (or (:cmd args) (:command args) ""))
              ("read_file" "write_file" "edit_file" "clj_edit" "hashline_edit" "patch_file")
              (str tool-name " " (or (:path args) (:file args) ""))
              "repl_eval" (str "repl_eval " (or (:action args) "eval")
                               (when-let [k (:kind args)] (str " " k))
                               (when-let [t (or (:target args) (:ns args) (:file args))] (str " " t)))
              "search" (str "search " (or (:query args) (:pattern args) ""))
              (str tool-name))
        clean (-> (session/redact-secrets (str raw))
                  (str/replace #"\s+" " ")
                  str/trim)]
    (if (> (count clean) 120)
      (str (subs clean 0 120) "…")
      clean)))

(def ^:private min-efficacy-shows 5)
(def ^:private min-efficacy-hit-rate 0.2)

(defn- wilson-bounds
  "95% Wilson score interval for `helped` out of `shown`. Wilson rather than the
   normal approximation because at helped = 0 the normal interval collapses to
   zero width — exactly the small-sample corner this lane prunes at, where a
   point estimate would read as a measurement."
  [helped shown]
  (let [n (double shown) z 1.96 z2 (* z z)
        p (/ (double helped) n)
        denom (+ 1.0 (/ z2 n))
        center (/ (+ p (/ z2 (* 2.0 n))) denom)
        half (/ (* z (Math/sqrt (+ (/ (* p (- 1.0 p)) n) (/ z2 (* 4.0 n n))))) denom)]
    [(max 0.0 (- center half)) (min 1.0 (+ center half))]))

(defn hit-rate-verdict
  "Three verdicts, not two (UniMem-Labs/unimem, RSI learn 2027-01-02): :helps
   when the interval's lower bound clears `min-rate`, :hurts when its upper bound
   falls below it, and :no-measurable-effect otherwise.

   Why this exists — a bare ratio called 0/5 a low-efficacy recipe. Measured:
   the 95% Wilson interval for 0/5 spans [0.00, 0.43], so a 20% floor is well
   inside it; 0/40 spans [0.00, 0.088] and genuinely excludes the floor. A ratio
   from five samples was wearing a measurement's clothes.

   Advisory only: `hint-effective?` still owns live suppression, so nothing
   about what a session sees changes here."
  ([recipe] (hit-rate-verdict recipe min-efficacy-hit-rate))
  ([recipe min-rate]
   (let [shown (long (or (:hints-shown recipe) 0))
         helped (long (or (:hints-helped recipe) 0))]
     (if (zero? shown)
       :no-measurable-effect
       (let [[lo hi] (wilson-bounds helped shown)]
         (cond (>= lo (double min-rate)) :helps
               (< hi (double min-rate)) :hurts
               :else :no-measurable-effect))))))

(defn hint-effective?
  "True when `recipe` is still eligible for live hint injection: either fewer
   than 5 shows observed, or empirical recovery hit-rate >= 20% (ADR 0210)."
  ([recipe] (hint-effective? recipe min-efficacy-shows min-efficacy-hit-rate))
  ([recipe min-shows min-rate]
   (let [shown (long (or (:hints-shown recipe) 0))
         helped (long (or (:hints-helped recipe) 0))]
     (or (< shown (long min-shows))
         (>= (/ (double helped) (double shown)) (double min-rate))))))

(defn lookup-hint
  "Pure/read: if an effective, hygienic crystallized recovery exists for
   `failure-key`, return a concise, actionable hint string; else nil.
   `cwd` (optional) scopes the hint: a recipe citing a path outside the current
   workspace is never injected, and neither is an argument-less generic one."
  ([fkey] (lookup-hint (load-recipes) fkey nil))
  ([recipes fkey] (lookup-hint recipes fkey nil))
  ([recipes fkey cwd]
   (when-let [{:keys [recovery-tool recovery-hint wins] :as rec} (get recipes fkey)]
     (when (and (hint-effective? rec) (not (generic-hint? recovery-hint)))
       (let [hint (str "Past verified recovery (" wins " win" (when (not= 1 wins) "s")
                       ") for " fkey ": try `" recovery-tool "` (" recovery-hint ").")]
         (when-not (out-of-scope-hint? hint cwd)
           hint))))))

(defn- record-hint-shown! [fkey now-ms]
  (when (and (string? fkey) (not (str/blank? fkey)))
    (let [p (store-path)]
      (fs/create-dirs (fs/parent p))
      (aio/with-file-lock (str p ".lock")
        (fn []
          (let [recipes (load-recipes)]
            (when-let [prev (get recipes fkey)]
              (let [nxt (-> prev
                            (update :hints-shown (fnil inc 0))
                            (assoc :last-shown-ms (long now-ms)))]
                (save-recipes! (assoc recipes fkey nxt))
                nxt))))))))

(defn record-recovery!
  "Persist a verified `[failure-key -> recovery]` win into the durable store.
   Refuses generic/argument-less hints and hints citing a path outside `cwd`
   (when `cwd` is known) so polluted recipes never enter the store."
  [{:keys [failed-tool recovery-tool recovery-hint now-ms hint-helped? cwd] fkey :failure/key}]
  (when (and (string? fkey) (not (str/blank? fkey)) (string? recovery-tool)
             (not (contains? retired-recovery-tools recovery-tool))
             (not (generic-hint? recovery-hint))
             (not (out-of-scope-hint? recovery-hint cwd)))
    (let [now (long (or now-ms (System/currentTimeMillis)))
          p (store-path)
          lock (str p ".lock")]
      (fs/create-dirs (fs/parent p))
      (aio/with-file-lock lock
        (fn []
          (let [recipes (load-recipes)
                prev (get recipes fkey)
                next-rec (cond-> {:failure/key fkey
                                  :failed-tool (str failed-tool)
                                  :recovery-tool (str recovery-tool)
                                  :recovery-hint (str recovery-hint)
                                  :wins (inc (long (or (:wins prev) 0)))
                                  :hints-shown (long (or (:hints-shown prev) 0))
                                  :hints-helped (+ (long (or (:hints-helped prev) 0)) (if hint-helped? 1 0))
                                  :first-win-ms (long (or (:first-win-ms prev) now))
                                  :last-win-ms now}
                           (:last-shown-ms prev) (assoc :last-shown-ms (:last-shown-ms prev))
                           hint-helped? (assoc :last-helped-ms now))
                updated (assoc recipes fkey next-rec)]
            (save-recipes! updated)
            next-rec))))))

(defn observe-outcome!
  "Live hook called from `post-tool-pipeline`.
   - On failure: records pending failure for `session-id`, increments `:hints-shown`
     when an effective hint is injected, and returns `:crystallizer/recovery-hint`.
   - On success after a recent failure in the same session: crystallizes the
     recovery recipe (crediting `:hints-helped` when a hint was shown) and clears
     the pending failure slot.
   Returns {:hint s-or-nil :crystallized recipe-or-nil}."
  [{:keys [session-id tool args ok? error now-ms persist? cwd]
    :or {persist? true}}]
  (let [sid (str (or session-id "default"))
        now (long (or now-ms (System/currentTimeMillis)))]
    (if ok?
      (if-let [prev (get @pending-failures sid)]
        (do
          (swap! pending-failures dissoc sid)
          (if (<= (- now (long (:at-ms prev))) recovery-window-ms)
            (let [hint (summarize-recovery tool args)
                  rec (when persist?
                        (record-recovery! {:failure/key (:failure/key prev)
                                           :failed-tool (:tool prev)
                                           :recovery-tool (str tool)
                                           :recovery-hint hint
                                           :hint-helped? (boolean (:hint-shown? prev))
                                           :cwd cwd
                                           :now-ms now}))]
              {:hint nil :crystallized rec})
            {:hint nil :crystallized nil}))
        {:hint nil :crystallized nil})
      (let [fkey (receipts/failure-key tool error)
            hint (lookup-hint (load-recipes) fkey cwd)]
        (when (and hint persist?)
          (record-hint-shown! fkey now))
        (swap! pending-failures assoc sid {:tool (str tool) :failure/key fkey
                                           :at-ms now :hint-shown? (boolean hint)})
        {:hint hint
         :crystallized nil}))))

(defn clear-pending! []
  (reset! pending-failures {}))

(defn maybe-observe!
  "Fail-open live hook for `autonomy_wiring/post-tool-pipeline`."
  [tname args res cfg persist?]
  (try
    (observe-outcome!
     {:session-id (:session/id cfg) :tool tname :args args :ok? (= :ok (:status res))
      :error (when (not= :ok (:status res)) (or (:error/message res) (:stderr res) (:output res)))
      :cwd (:cwd cfg)
      :persist? (boolean persist?)})
    (catch Throwable t
      (binding [*out* *err*] (println (str "[autonomy:crystallizer] " (.getMessage t))))
      nil)))

(defn sync-knowledge!
  "Render high-confidence crystallized recoveries (`wins >= min-wins`, default 2)
   to `brain/knowledge/crystallized-recoveries.md`. Returns {:path s :count n}."
  ([] (sync-knowledge! {:min-wins 2}))
  ([{:keys [min-wins] :or {min-wins 2}}]
   (let [recipes (->> (vals (load-recipes))
                      (filter #(>= (long (or (:wins %) 0)) (long min-wins)))
                      (sort-by (juxt (comp - :wins) :failure/key))
                      vec)
         p (knowledge-path)]
     (fs/create-dirs (fs/parent p))
     (spit p
           (str "# Crystallized Recovery Playbooks\n\n"
                "Keywords: recovery, failure, crystallized, playbook, tool error\n\n"
                "Auto-generated by `bb crystallize sync` (ADR 0200). Verified `[failure -> recovery]` pairs:\n\n"
                (if (empty? recipes)
                  "_No high-confidence recovery playbooks crystallized yet._\n"
                  (str "| Failure Signature | Failed Tool | Recovery Tool | Verified Pattern | Wins |\n"
                       "|---|---|---|---|---:|\n"
                       (str/join "\n"
                                 (map (fn [{:keys [failed-tool recovery-tool recovery-hint wins] fkey :failure/key}]
                                        (format "| `%s` | `%s` | `%s` | `%s` | %d |"
                                                fkey failed-tool recovery-tool
                                                (str/replace (str recovery-hint) "|" "\\|") wins))
                                      recipes))
                       "\n"))))
     {:path p :count (count recipes)})))

(defn format-status []
  (let [recipes (->> (vals (load-recipes))
                     (sort-by (juxt (comp - :wins) :failure/key))
                     vec)]
    (if (empty? recipes)
      "Crystallizer: 0 verified recovery recipes stored."
      (str "Crystallizer: " (count recipes) " verified recovery recipe(s):\n"
           (str/join "\n"
                     (map (fn [{:keys [failed-tool recovery-tool recovery-hint wins] fkey :failure/key}]
                            (format "- [%d wins] %s (%s) -> %s (%s)"
                                    wins fkey failed-tool recovery-tool recovery-hint))
                          (take 15 recipes)))))))

(defn extract-turn-recoveries
  "Pure: mine verified `[failure/key -> recovery]` pairs from one persisted
   successful turn (requires non-blank `:assistant/final`). Joins `:tool/requests`
   and `:tool/results` by `:tool/id` when present, falling back to positional index."
  [turn]
  (let [final-s (str (or (:assistant/final turn) ""))
        reqs (vec (or (:tool/requests turn) []))
        ress (vec (or (:tool/results turn) []))
        req-by-id (into {} (keep (fn [r] (when-let [id (or (:tool/id r) (:id r))] [id r])) reqs))]
    (if (or (str/blank? final-s) (empty? ress))
      []
      (loop [i 0
             pending nil
             acc []]
        (if (>= i (count ress))
          acc
          (let [r (nth ress i)
                tname (str (or (:tool/name r) (:name r) "tool"))
                ok? (and (= :ok (:status r)) (not (false? (:ok? r))))
                req (or (when-let [id (or (:tool/id r) (:id r))] (get req-by-id id))
                        (nth reqs i nil))
                args (or (:tool/args req) (:args req) {})]
            (if ok?
              (let [acc' (if (and pending (not (contains? retired-recovery-tools tname)))
                           (conj acc {:failure/key (:failure/key pending)
                                      :failed-tool (:tool pending)
                                      :recovery-tool tname
                                      :recovery-hint (summarize-recovery tname args)})
                           acc)]
                (recur (inc i) nil acc'))
              (let [err (or (:error/message r) (:stderr r) (:output r) "failed")
                    fkey (receipts/failure-key tname err)]
                (recur (inc i) {:tool tname :failure/key fkey} acc)))))))))

(defn aggregate-recoveries
  "Pure: group mined recovery pairs by `:failure/key`, pick the majority-vote
   `[recovery-tool recovery-hint]` pattern per signature, sum `:wins`, and
   prune to the top `max-recipes` highest-confidence recipes."
  ([pairs] (aggregate-recoveries pairs (System/currentTimeMillis)))
  ([pairs now-ms]
   (let [now (long now-ms)]
     (->> pairs
          (group-by :failure/key)
          (map (fn [[fkey xs]]
                 (let [[best-tool best-hint]
                       (->> xs
                            (map (juxt :recovery-tool :recovery-hint))
                            frequencies
                            (sort-by (fn [[k cnt]] [(- cnt) (first k) (second k)]))
                            ffirst)]
                   [fkey {:failure/key fkey
                          :failed-tool (:failed-tool (first xs))
                          :recovery-tool best-tool
                          :recovery-hint best-hint
                          :wins (count xs)
                          :first-win-ms now
                          :last-win-ms now}])))
          (into {})
          prune-recipes))))

(defn backfill-from-sessions!
  "Train the Episodic Recovery Crystallizer from all persisted successful turns
   under `sessions-dir` (default `<home>/state/sessions`). Idempotent: computes
   majority-vote recipes across all sessions and persists unless `:dry-run?`."
  ([] (backfill-from-sessions! {}))
  ([{:keys [sessions-dir dry-run?]}]
   (let [dir (str (or sessions-dir (fs/path (config/home) "state" "sessions")))
         files (if (fs/directory? dir)
                 (->> (fs/glob dir "*.edn") (map str) sort vec)
                 [])
         acc (reduce (fn [st f]
                       (try
                         (let [raw (edn/read-string (slurp f))
                               turns (cond (vector? raw) raw
                                           (map? raw) (or (:turns raw) (:history raw) [])
                                           :else [])
                               valid-turns (filter map? turns)
                               ok-turns (filter #(not (str/blank? (str (:assistant/final %)))) valid-turns)
                               pairs (mapcat extract-turn-recoveries ok-turns)]
                           (-> st
                               (update :files-scanned inc)
                               (update :turns-scanned + (count valid-turns))
                               (update :successful-turns + (count ok-turns))
                               (update :pairs into pairs)))
                         (catch Exception _ st)))
                     {:files-scanned 0 :turns-scanned 0 :successful-turns 0 :pairs []}
                     files)
         recipes (aggregate-recoveries (:pairs acc))]
     (when (and (not dry-run?) (seq recipes))
       (save-recipes! recipes))
     {:files-scanned (:files-scanned acc)
      :turns-scanned (:turns-scanned acc)
      :successful-turns (:successful-turns acc)
      :pairs-extracted (count (:pairs acc))
      :recipes-stored (count recipes)
      :high-confidence (count (filter #(>= (long (:wins %)) 2) (vals recipes)))
      :dry-run? (boolean dry-run?)})))

(defn efficacy-report
  "Empirical intervention efficacy report across stored recovery recipes (ADR 0210)."
  ([] (efficacy-report {}))
  ([{:keys [min-shows min-hit-rate]
     :or {min-shows min-efficacy-shows min-hit-rate min-efficacy-hit-rate}}]
   (let [recipes (vals (load-recipes))
         measured (filter #(pos? (long (or (:hints-shown %) 0))) recipes)
         shown (reduce + 0 (map #(long (or (:hints-shown %) 0)) measured))
         helped (reduce + 0 (map #(long (or (:hints-helped %) 0)) measured))
         low (->> measured
                  (remove #(hint-effective? % min-shows min-hit-rate))
                  (sort-by :failure/key)
                  (mapv (fn [{:keys [recovery-tool hints-shown hints-helped] fkey :failure/key :as r}]
                          {:failure/key fkey :recovery-tool recovery-tool
                           :hints-shown (long (or hints-shown 0))
                           :hints-helped (long (or hints-helped 0))
                           :verdict (hit-rate-verdict r min-hit-rate)})))]
     {:total-recipes (count recipes)
      :measured-recipes (count measured)
      :hints-shown shown
      :hints-helped helped
      :overall-hit-rate (when (pos? shown) (/ (double helped) (double shown)))
      :low-efficacy low})))

(defn prune-low-efficacy!
  "Prune recipes whose live hint hit-rate fell below `min-hit-rate` (default 20%)
   after at least `min-shows` (default 5) injections. Supports `:dry-run? true`."
  ([] (prune-low-efficacy! {}))
  ([{:keys [min-shows min-hit-rate dry-run?]
     :or {min-shows min-efficacy-shows min-hit-rate min-efficacy-hit-rate}}]
   (let [recipes (load-recipes)
         drop-keys (->> (vals recipes)
                        (remove #(hint-effective? % min-shows min-hit-rate))
                        (map :failure/key)
                        sort
                        vec)]
     (when (and (not dry-run?) (seq drop-keys))
       (save-recipes! (apply dissoc recipes drop-keys)))
     {:checked (count recipes)
      :low-efficacy-count (count drop-keys)
      :pruned-count (if dry-run? 0 (count drop-keys))
      :pruned-keys drop-keys
      :dry-run? (boolean dry-run?)})))

(defn format-efficacy []
  (let [{:keys [total-recipes measured-recipes hints-shown hints-helped overall-hit-rate low-efficacy]}
        (efficacy-report)]
    (if (zero? hints-shown)
      (str "Crystallizer Efficacy: " total-recipes " recipes stored, 0 live hints shown yet.")
      (let [measured-low (count (filter #(= :hurts (:verdict %)) low-efficacy))
            unmeasured (count (filter #(= :no-measurable-effect (:verdict %)) low-efficacy))]
        (format (str "Crystallizer Efficacy: %.1f%% hit-rate (%d/%d helped across %d/%d recipes; "
                     "%d suppressed: %d measurably below %.0f%% hit-rate, %d unmeasured at this sample size)")
                (* 100.0 (double overall-hit-rate)) hints-helped hints-shown measured-recipes total-recipes
                (count low-efficacy) measured-low (* 100.0 (double min-efficacy-hit-rate)) unmeasured)))))

(defn -main [& [cmd flag]]
  (case (or cmd "status")
    "backfill" (let [dry? (= "--dry-run" flag)
                     res (backfill-from-sessions! {:dry-run? dry?})]
                 (println (str "Backfill" (when dry? " (dry-run)") ": "
                               (:files-scanned res) " sessions, "
                               (:successful-turns res) " successful turns, "
                               (:pairs-extracted res) " pairs -> "
                               (:recipes-stored res) " recipes ("
                               (:high-confidence res) " with >=2 wins)")))
    "efficacy" (println (format-efficacy))
    "prune" (println (pr-str (prune-low-efficacy! {:dry-run? (= "--dry-run" flag)})))
    "sync" (let [{:keys [path count]} (sync-knowledge!)]
             (println (str "Synced " count " crystallized playbook(s) -> " path)))
    "clear" (do (save-recipes! {}) (clear-pending!) (println "Cleared crystallized recipes."))
    (println (format-status))))
