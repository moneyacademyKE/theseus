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

(defn lookup-hint
  "Pure/read: if a crystallized recovery exists for `failure-key`, return a
   concise, actionable hint string; else nil."
  ([fkey] (lookup-hint (load-recipes) fkey))
  ([recipes fkey]
   (when-let [{:keys [recovery-tool recovery-hint wins]} (get recipes fkey)]
     (str "Past verified recovery (" wins " win" (when (not= 1 wins) "s")
          ") for " fkey ": try `" recovery-tool "` (" recovery-hint ")."))))

(defn record-recovery!
  "Persist a verified `[failure-key -> recovery]` win into the durable store."
  [{:keys [failed-tool recovery-tool recovery-hint now-ms] fkey :failure/key}]
  (when (and (string? fkey) (not (str/blank? fkey)) (string? recovery-tool)
             (not (contains? retired-recovery-tools recovery-tool)))
    (let [now (long (or now-ms (System/currentTimeMillis)))
          p (store-path)
          lock (str p ".lock")]
      (fs/create-dirs (fs/parent p))
      (aio/with-file-lock lock
        (fn []
          (let [recipes (load-recipes)
                prev (get recipes fkey)
                next-rec {:failure/key fkey
                          :failed-tool (str failed-tool)
                          :recovery-tool (str recovery-tool)
                          :recovery-hint (str recovery-hint)
                          :wins (inc (long (or (:wins prev) 0)))
                          :first-win-ms (long (or (:first-win-ms prev) now))
                          :last-win-ms now}
                updated (assoc recipes fkey next-rec)]
            (save-recipes! updated)
            next-rec))))))

(defn observe-outcome!
  "Live hook called from `post-tool-pipeline`.
   - On failure: records pending failure for `session-id` and returns any
     existing verified recovery hint string (`:crystallizer/recovery-hint`).
   - On success after a recent failure in the same session: crystallizes the
     recovery recipe and clears the pending failure slot.
   Returns {:hint s-or-nil :crystallized recipe-or-nil}."
  [{:keys [session-id tool args ok? error now-ms persist?]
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
                                           :now-ms now}))]
              {:hint nil :crystallized rec})
            {:hint nil :crystallized nil}))
        {:hint nil :crystallized nil})
      (let [fkey (receipts/failure-key tool error)]
        (swap! pending-failures assoc sid {:tool (str tool) :failure/key fkey :at-ms now})
        {:hint (lookup-hint fkey)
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
    "sync" (let [{:keys [path count]} (sync-knowledge!)]
             (println (str "Synced " count " crystallized playbook(s) -> " path)))
    "clear" (do (save-recipes! {}) (clear-pending!) (println "Cleared crystallized recipes."))
    (println (format-status))))
