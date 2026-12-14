(ns bb-agent.plan
  "Unified Plan Engine v2 — Goal-Runner parity inside normal prompts (ADRs 0136–0137).

   Persists per-session plans under `state/plans/<session-id>.edn` with:
   - Step DAG dependencies (`:depends-on`), per-step timings (`:duration-ms`),
     adaptive `skip` & `add_step`, and whole-plan `verify_all_cmd` gate.
   - Live Telegram HTML checklist card rendering (`render-plan-card-html`)
     + automatic archival to `state/plans/archive/` (pruned to last 50).
   - Per-step shadow-git checkpoint & auto-rollback on `verify_cmd` failure,
     plus stall-triggered escalation (`:fail-count >= 2`).
   - Bounded post-restart auto-resume (`resumable-plans`, `record-resume!`, `resume-prompt`)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.plan-manifest :as pm]
            [bb-agent.platform :as platform]
            [bb-agent.session :as session]
            [bb-agent.time-travel :as time-travel]
            [clojure.string :as str]))

(def ^:private gated-tools
  #{"write_file" "edit_file" "shell" "launch_goal" "spawn_subagent"})

(def ^:private default-max-resumes 3)
(def ^:private max-archived-plans 50)
(def ^:private terminal-step-statuses #{:done :skipped})

(def ^:private safe-session-id session/safe-session-id)

(defn- plans-dir []
  (fs/path (config/home) "state" "plans"))

(defn- archive-dir []
  (fs/path (plans-dir) "archive"))

(defn plan-file [session-id]
  (fs/path (plans-dir) (str (safe-session-id session-id) ".edn")))

(defn load-plan [session-id]
  (when-not (str/blank? (str (or session-id "")))
    (aio/read-edn-safe (plan-file session-id) nil)))

(defn has-active-plan? [session-id]
  (let [p (load-plan session-id)]
    (boolean (and (map? p) (= :active (:status p)) (seq (:steps p))))))

(defn incomplete-steps
  "Return unfinished steps (not `:done` or `:skipped`) for an active plan, or nil."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when (= :active (:status p))
      (seq (remove #(contains? terminal-step-statuses (:status %)) (:steps p))))))

(defn completion-gate-nudge
  "Build a crisp mechanical nudge when the model tries to finalize with unfinished plan steps."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when-let [rem (incomplete-steps session-id)]
      (str "Active plan \"" (:title p) "\" still has " (count rem)
           " unfinished step(s): "
           (str/join "; " (map #(str (:index %) ". " (:title %)) (take 5 rem)))
           ". Complete and verify them via `plan {action: \"complete\"}` (or `skip` if obsolete) before finishing, "
           "or call `plan {action: \"clear\"}` if the plan was intentionally abandoned."))))

(defn- esc-html [s]
  (-> (str (or s ""))
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn- fmt-ms [ms]
  (when (and (number? ms) (>= (long ms) 100))
    (let [secs (/ (double ms) 1000.0)]
      (if (< secs 60.0)
        (format "%.1fs" secs)
        (format "%dm%02ds" (long (quot secs 60)) (long (mod secs 60)))))))

(defn render-plan-card-html
  "Render a clean, live Telegram HTML checklist card for `plan` (ADRs 0136–0137)."
  [plan]
  (when (map? plan)
    (let [steps (vec (or (:steps plan) []))
          total (count steps)
          finished-count (count (filter #(contains? terminal-step-statuses (:status %)) steps))
          archived? (or (= :completed (:status plan)) (and (pos? total) (= finished-count total)))
          header (str "<b>" (if archived? "✅ " "📋 ") (esc-html (:title plan)) "</b>")
          lines (map (fn [{:keys [title status duration-ms]}]
                       (let [dur (when-let [d (fmt-ms duration-ms)] (str " (" d ")"))]
                         (case status
                           :done (str "☑️ " (esc-html title) dur)
                           :skipped (str "⏭️ " (esc-html title))
                           :in-progress (str "⏳ <b>" (esc-html title) "</b>")
                           (str "⬜ " (esc-html title)))))
                     steps)
          total-ms (when (and archived? (:created-at plan) (:completed-at plan))
                     (max 0 (- (long (:completed-at plan)) (long (:created-at plan)))))
          footer (if archived?
                   (if-let [d (fmt-ms total-ms)]
                     (str "<i>Plan completed and archived in " d ".</i>")
                     "<i>Plan completed and archived.</i>")
                   (str "<i>" finished-count "/" total " steps completed</i>"))]
      (str header "\n" (str/join "\n" lines) "\n" footer))))

(defn plan-state-block
  "Render a compact harness-written `## PLAN STATE (harness)` block for
   injection into the system prompt when the session has an active plan."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when (and (= :active (:status p)) (seq (:steps p)))
      (str "## PLAN STATE (harness)\n"
           "Title: " (:title p) "\n"
           (when (seq (:may-touch p))
             (str "May-touch: " (str/join ", " (:may-touch p)) "\n"))
           (str/join "\n"
                     (map (fn [{:keys [index title status depends-on fail-history]}]
                            (str "[" (name (or status :pending)) "] " index ". " title
                                 (when (seq depends-on) (str " (after " (str/join "," depends-on) ")"))
                                 (pm/format-fail-history fail-history)))
                          (:steps p)))))))

(defn plan-gate-blocked?
  "True when cfg sets :plan/gate-after-tool-calls N, the turn has already
   executed >= N tool calls, tool-name is a mutating/control tool, and the
   session has no active plan."
  [cfg tool-name]
  (let [threshold (:plan/gate-after-tool-calls cfg)
        used (long (or (:turn/tool-calls cfg) 0))
        sid (:session/id cfg)]
    (and (integer? threshold)
         (pos? threshold)
         (>= used threshold)
         (contains? gated-tools tool-name)
         (not (has-active-plan? sid)))))

(defn- normalize-step [idx raw]
  (let [title (str/trim (str (if (map? raw) (or (:title raw) (get raw "title") "") raw)))
        deps (when (map? raw)
               (->> (or (:depends-on raw) (:depends_on raw) (get raw "depends_on") [])
                    (keep #(when (integer? %) (long %))) distinct vec))]
    (when-not (str/blank? title)
      (cond-> {:index (inc idx) :title title :status :pending}
        (seq deps) (assoc :depends-on deps)))))

(defn init-plan!
  ([session-id title steps] (init-plan! session-id title steps {}))
  ([session-id title steps {:keys [verify-all-cmd max-resumes may-touch]
                            :or {max-resumes default-max-resumes}}]
   (let [clean-steps (->> steps (keep-indexed normalize-step)
                          (map-indexed (fn [i st] (assoc st :index (inc i)))) vec)
         clean-globs (->> (or may-touch []) (map #(str/trim (str %))) (remove str/blank?) distinct vec)
         record (cond-> {:session/id (safe-session-id session-id)
                         :title (str/trim (str (or title "Session Plan")))
                         :status :active
                         :created-at (System/currentTimeMillis)
                         :resume-count 0
                         :max-resumes (max 1 (long (or max-resumes default-max-resumes)))
                         :steps clean-steps}
                  (and (string? verify-all-cmd) (not (str/blank? verify-all-cmd)))
                  (assoc :verify-all-cmd verify-all-cmd)
                  (seq clean-globs) (assoc :may-touch clean-globs))]
     (aio/write-private-file! (plan-file session-id) (pr-str record))
     record)))

(defn may-touch-check [session-id target-path workspace]
  (pm/check-may-touch (load-plan session-id) target-path workspace))

(defn- update-step! [session-id step-idx f]
  (let [f-path (plan-file session-id)]
    (aio/update-edn!
     f-path nil
     (fn [p]
       (when (map? p)
         (update p :steps
                 (fn [steps]
                   (mapv (fn [st]
                           (if (= (long step-idx) (long (:index st)))
                             (f st)
                             st))
                         steps))))))))

(defn- unsatisfied-deps [plan step]
  (let [by-idx (into {} (map (juxt #(long (:index %)) identity) (:steps plan)))]
    (->> (:depends-on step)
         (filter (fn [dep-idx]
                   (let [d (get by-idx (long dep-idx))]
                     (not (contains? terminal-step-statuses (:status d))))))
         vec)))

(defn- run-verify-cmd [cmd cwd]
  (let [dir (if (and (string? cwd) (fs/directory? cwd)) cwd (str (config/home)))]
    (try
      (let [proc (p/process (platform/bash-argv cmd) {:dir dir :out :string :err :string :continue true})
            res (deref proc 30000 ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :exit -1 :error "verification command timed out (30s)"})
          {:ok? (zero? (:exit res))
           :exit (:exit res)
           :stdout (:out res)
           :stderr (:err res)}))
      (catch Exception e
        {:ok? false :exit -1 :error (or (ex-message e) (.getName (class e)))}))))

(defn- archive-plan-snapshot! [plan]
  (try
    (let [adir (archive-dir)
          fname (str (safe-session-id (:session/id plan)) "-" (System/currentTimeMillis) ".edn")]
      (fs/create-dirs adir)
      (aio/write-private-file! (fs/path adir fname) (pr-str plan))
      (let [files (->> (fs/glob adir "*.edn")
                       (sort-by #(- (.toMillis (fs/last-modified-time %)))))]
        (doseq [stale (drop max-archived-plans files)]
          (fs/delete-if-exists stale))))
    (catch Exception e
      (binding [*out* *err*]
        (println "[plan] archive snapshot failed:" (.getMessage e))))))

(defn list-archived-plans
  "Return recently archived completed plans newest-first."
  ([] (list-archived-plans 20))
  ([limit]
   (let [adir (archive-dir)]
     (if-not (fs/directory? adir)
       []
       (->> (fs/glob adir "*.edn")
            (sort-by #(- (.toMillis (fs/last-modified-time %))))
            (take (max 1 (long limit)))
            (keep #(aio/read-edn-safe % nil))
            vec)))))

(defn- maybe-step-checkpoint! [session-id step-idx cwd]
  (when (and (string? cwd) (fs/directory? cwd) (fs/exists? (fs/path cwd ".git")))
    (try
      (let [cp (time-travel/record-checkpoint! session-id cwd (str "plan-step-" step-idx))]
        (when (:ok? cp) (:step-id cp)))
      (catch Exception e
        (binding [*out* *err*]
          (println "[plan] step checkpoint failed:" (.getMessage e)))
        nil))))

(defn start-step!
  ([session-id step-idx] (start-step! session-id step-idx {}))
  ([session-id step-idx {:keys [cwd auto-checkpoint?] :or {auto-checkpoint? true}}]
   (when-let [p (load-plan session-id)]
     (when-let [st (first (filter #(= (long step-idx) (long (:index %))) (:steps p)))]
       (let [unmet (unsatisfied-deps p st)]
         (if (seq unmet)
           {:error (str "Step " step-idx " blocked by unfinished dependency step(s): " (str/join ", " unmet))}
           (let [cp-id (when auto-checkpoint?
                         (maybe-step-checkpoint! session-id step-idx cwd))]
             (update-step! session-id step-idx
                           #(cond-> (assoc % :status :in-progress :started-at (System/currentTimeMillis))
                              cp-id (assoc :checkpoint-id cp-id))))))))))

(defn- finalize-if-complete! [session-id cwd]
  (let [p (load-plan session-id)
        all-terminal? (and (map? p) (seq (:steps p))
                           (every? #(contains? terminal-step-statuses (:status %)) (:steps p)))]
    (if-not all-terminal?
      {:ok true :plan p}
      (if-let [gcmd (:verify-all-cmd p)]
        (let [gv (run-verify-cmd gcmd cwd)]
          (if (:ok? gv)
            (let [done-p (aio/update-edn! (plan-file session-id) nil
                                          #(assoc % :status :completed
                                                  :completed-at (System/currentTimeMillis)
                                                  :verified-all-by gcmd))]
              (archive-plan-snapshot! done-p)
              {:ok true :plan done-p :verify-all gv})
            {:error (str "Whole-plan verify_all_cmd failed (exit " (:exit gv) "): "
                         (str/trim (str (:stderr gv) " " (:stdout gv))))
             :plan p
             :verify-all gv}))
        (let [done-p (aio/update-edn! (plan-file session-id) nil
                                      #(assoc % :status :completed
                                              :completed-at (System/currentTimeMillis)))]
          (archive-plan-snapshot! done-p)
          {:ok true :plan done-p})))))

(defn- mark-step-done! [session-id step-idx verify-cmd note]
  (let [now (System/currentTimeMillis)]
    (update-step! session-id step-idx
                  (fn [st]
                    (let [dur (when (:started-at st) (max 0 (- now (long (:started-at st)))))]
                      (cond-> (assoc st :status :done :completed-at now)
                        (some? dur) (assoc :duration-ms dur)
                        verify-cmd (assoc :verified-by verify-cmd)
                        note (assoc :note note)))))))

(defn complete-step! [session-id step-idx {:keys [verify-cmd cwd note rollback-on-fail?]}]
  (if-let [p (load-plan session-id)]
    (if-let [target-step (first (filter #(= (long step-idx) (long (:index %))) (:steps p)))]
      (let [unmet (unsatisfied-deps p target-step)]
        (if (seq unmet)
          {:error (str "Step " step-idx " blocked by unfinished dependency step(s): " (str/join ", " unmet))}
          (if (and (string? verify-cmd) (not (str/blank? verify-cmd)))
            (let [v (run-verify-cmd verify-cmd cwd)]
              (if (:ok? v)
                (do (mark-step-done! session-id step-idx verify-cmd note)
                    (assoc (finalize-if-complete! session-id cwd) :verify v))
                (let [fail-count (inc (long (or (:fail-count target-step) 0)))
                      fail-history (pm/append-fail-history (:fail-history target-step) fail-count verify-cmd v)
                      updated-p (update-step! session-id step-idx #(assoc % :fail-count fail-count :fail-history fail-history))
                      cp-id (:checkpoint-id target-step)
                      rb (when (and rollback-on-fail? cp-id (string? cwd) (fs/directory? cwd))
                           (try (time-travel/restore-step! session-id cwd cp-id)
                                (catch Exception e
                                  (binding [*out* *err*] (println "[plan] auto-rollback failed:" (.getMessage e)))
                                  {:ok? false})))
                      escalate? (>= fail-count 2)]
                  (cond-> {:error (str "Verification failed (exit " (:exit v) "): " (str/trim (str (:stderr v) " " (:stdout v))))
                           :plan updated-p :verify v :fail-count fail-count :fail-history fail-history}
                    (:ok? rb) (assoc :rolled-back? true :checkpoint-id cp-id)
                    escalate? (assoc :escalate-recommended? true
                                     :hint "Step failed verification 2+ times — review :fail-history and escalate or reframe approach.")))))
            (do (mark-step-done! session-id step-idx nil note)
                (finalize-if-complete! session-id cwd)))))
      {:error (str "Unknown plan step: " step-idx)})
    {:error "No active plan for this session"}))

(defn skip-step!
  "Mark a plan step `:skipped` with optional `:reason` and auto-archive if all steps are terminal."
  [session-id step-idx {:keys [reason cwd]}]
  (if-let [p (load-plan session-id)]
    (if-not (some #(= (long step-idx) (long (:index %))) (:steps p))
      {:error (str "Unknown plan step: " step-idx)}
      (do (update-step! session-id step-idx
                        #(cond-> (assoc % :status :skipped :skipped-at (System/currentTimeMillis))
                           reason (assoc :skip-reason (str reason))))
          (finalize-if-complete! session-id cwd)))
    {:error "No active plan for this session"}))

(defn add-step!
  "Append a newly discovered step to an active plan without losing completed work."
  [session-id title {:keys [depends-on]}]
  (let [t (str/trim (str (or title "")))]
    (cond
      (str/blank? t) {:error "add_step requires non-blank :title"}
      (nil? (load-plan session-id)) {:error "No active plan for this session"}
      :else
      {:ok true
       :plan (aio/update-edn!
              (plan-file session-id) nil
              (fn [p]
                (let [nxt-idx (inc (count (:steps p)))
                      deps (->> (or depends-on []) (keep #(when (integer? %) (long %))) distinct vec)
                      st (cond-> {:index nxt-idx :title t :status :pending}
                           (seq deps) (assoc :depends-on deps))]
                  (-> p
                      (assoc :status :active)
                      (update :steps (fnil conj []) st)))))})))

(defn clear-plan! [session-id]
  (let [p (plan-file session-id)]
    (when (fs/exists? p)
      (fs/delete p))
    {:cleared? true}))

;; ── Auto-Resume Discovery & Prompt Builder (Gap A) ───────────────────────────

(defn resumable-plans
  "Return active plans with unfinished steps whose `:resume-count` is below `:max-resumes`."
  []
  (let [pdir (plans-dir)]
    (if-not (fs/directory? pdir)
      []
      (->> (fs/glob pdir "*.edn")
           (keep #(aio/read-edn-safe % nil))
           (filter (fn [p]
                     (and (= :active (:status p))
                          (some #(not (contains? terminal-step-statuses (:status %))) (:steps p))
                          (< (long (or (:resume-count p) 0))
                             (long (or (:max-resumes p) default-max-resumes))))))
           (sort-by :created-at)
           vec))))

(defn record-resume!
  "Increment `:resume-count` and stamp `:last-resumed-at` on `session-id`'s active plan."
  [session-id]
  (aio/update-edn! (plan-file session-id) nil
                   (fn [p]
                     (when (map? p)
                       (-> p
                           (update :resume-count (fnil inc 0))
                           (assoc :last-resumed-at (System/currentTimeMillis)))))))

(defn resume-prompt
  "Build a grounded auto-resume prompt for an unfinished active plan."
  [p]
  (when (map? p)
    (let [done (filter #(= :done (:status %)) (:steps p))
          nxt (first (remove #(contains? terminal-step-statuses (:status %)) (:steps p)))]
      (str "Resume active plan \"" (:title p) "\" (resume "
           (long (or (:resume-count p) 0)) "/" (long (or (:max-resumes p) default-max-resumes)) "). "
           (when (seq done)
             (str "Completed: " (str/join ", " (map :title done)) ". "))
           (when nxt
             (str "Next unfinished step: #" (:index nxt) " " (:title nxt) ". "))
           "Continue and verify via `plan {action: \"complete\"}`."))))

(defn- emit-plan! [cfg event]
  (when-let [emit (:status/emit cfg)]
    (try (emit event)
         (catch Exception e
           (binding [*out* *err*]
             (println "[plan] status emit failed:" (.getMessage e)))))))

(defn run-plan-tool
  "Execute a `plan` tool request and return a standard tool result map."
  [{:keys [action title steps step verify_cmd verify_all_cmd note reason rollback_on_fail depends_on]} cfg]
  (let [sid (or (:session/id cfg) "default")
        act (str/lower-case (str/replace (str (or action "status")) "-" "_"))]
    (case act
      "init"
      (if (and (sequential? steps) (seq steps))
        (let [p (init-plan! sid title steps {:verify-all-cmd verify_all_cmd})]
          (emit-plan! cfg {:status :plan/update :plan p})
          {:tool/name "plan" :status :ok :executed? true :plan p})
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan init requires a non-empty :steps vector"})

      "start"
      (if (integer? step)
        (let [p (start-step! sid step {:cwd (:cwd cfg)
                                       :auto-checkpoint? (not (false? (:plan/auto-checkpoint? cfg)))})]
          (cond
            (nil? p)
            {:tool/name "plan" :status :error :executed? false
             :error/message "No active plan for this session"}
            (:error p)
            {:tool/name "plan" :status :error :executed? false :error/message (:error p)}
            :else
            (do (emit-plan! cfg {:status :plan/update :plan p})
                {:tool/name "plan" :status :ok :executed? true :plan p})))
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan start requires integer :step"})

      "complete"
      (if (integer? step)
        (let [res (complete-step! sid step {:verify-cmd verify_cmd
                                            :cwd (:cwd cfg)
                                            :note note
                                            :rollback-on-fail? (or (boolean rollback_on_fail)
                                                                   (boolean (:plan/auto-rollback? cfg)))})]
          (when (:plan res)
            (emit-plan! cfg {:status :plan/update :plan (:plan res)}))
          (when (:escalate-recommended? res)
            (emit-plan! cfg {:status :plan/escalate :step step :fail-count (:fail-count res)}))
          (if (:ok res)
            (cond-> {:tool/name "plan" :status :ok :executed? true
                     :plan (:plan res) :verify (:verify res)}
              (:verify-all res) (assoc :verify-all (:verify-all res)))
            (cond-> {:tool/name "plan" :status :error :executed? false
                     :error/message (:error res) :verify (:verify res)
                     :fail-count (:fail-count res)}
              (:rolled-back? res) (assoc :rolled-back? true :checkpoint-id (:checkpoint-id res))
              (:escalate-recommended? res) (assoc :escalate-recommended? true :hint (:hint res)))))
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan complete requires integer :step"})

      "skip"
      (if (integer? step)
        (let [res (skip-step! sid step {:reason reason :cwd (:cwd cfg)})]
          (when (:plan res) (emit-plan! cfg {:status :plan/update :plan (:plan res)}))
          (if (:ok res)
            {:tool/name "plan" :status :ok :executed? true :plan (:plan res)}
            {:tool/name "plan" :status :error :executed? false :error/message (:error res)}))
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan skip requires integer :step"})

      "add_step"
      (let [res (add-step! sid title {:depends-on depends_on})]
        (if (:ok res)
          (do (emit-plan! cfg {:status :plan/update :plan (:plan res)})
              {:tool/name "plan" :status :ok :executed? true :plan (:plan res)})
          {:tool/name "plan" :status :error :executed? false :error/message (:error res)}))

      "status"
      {:tool/name "plan" :status :ok :executed? true :plan (load-plan sid)}

      "clear"
      (assoc (clear-plan! sid) :tool/name "plan" :status :ok :executed? true)

      {:tool/name "plan" :status :error :executed? false
       :error/message (str "Unknown plan action: " action)})))

(defn -main [& args]
  (let [[cmd sid] args]
    (case cmd
      "active" (doseq [p (resumable-plans)]
                 (println (str (:session/id p) " — " (:title p) " (" (count (incomplete-steps (:session/id p))) " remaining)")))
      "archive" (doseq [p (list-archived-plans 20)]
                  (println (str (:session/id p) " — " (:title p) " [" (name (or (:status p) :completed)) "]")))
      "show" (println (or (some-> (load-plan (or sid "default")) pr-str) "(no plan)"))
      (println (str "Active resumable plans: " (count (resumable-plans))
                    " | Archived plans: " (count (list-archived-plans 50)))))))
