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
  (:require [bb-agent.graph-advice :as graph-advice]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.plan-batch :as plan-batch]
            [bb-agent.plan-manifest :as pm]
            [bb-agent.plan-progress :as progress]
            [bb-agent.platform :as platform]
            [bb-agent.session :as session]
            [bb-agent.time-travel :as time-travel]
            [clojure.string :as str]))

(def ^:private gated-tools
  #{"write_file" "edit_file" "shell" "launch_goal" "spawn_subagent"})

(def ^:private default-max-resumes 3)
(def ^:private max-archived-plans 50)
(def ^:private safe-session-id session/safe-session-id)

(defn- plans-dir []
  (fs/path (config/home) "state" "plans"))

(defn- archive-dir []
  (fs/path (plans-dir) "archive"))

(defn plan-file [session-id]
  (fs/path (plans-dir) (str (safe-session-id session-id) ".edn")))

(defn load-plan [session-id]
  (when-not (str/blank? (str (or session-id "")))
    (aio/read-edn-cached (plan-file session-id) nil)))

(defn has-active-plan? [session-id]
  (let [p (load-plan session-id)]
    (boolean (and (map? p) (= :active (:status p)) (seq (:steps p))))))

(defn incomplete-steps
  "Return work blocking active-plan completion: unfinished steps, or a :verify-all item."
  [session-id]
  (progress/remaining-work (load-plan session-id)))

(defn completion-gate-nudge
  "Build a mechanical nudge when the model tries to finalize an unfinished plan."
  [session-id]
  (let [plan (load-plan session-id)
        work (progress/remaining-work plan)]
    (when (seq work)
      (if (= :verify-all (:kind (first work)))
        (:prompt (first work))
        (str "Active plan \"" (:title plan) "\" still has " (count work)
             " unfinished step(s): "
             (str/join "; " (map #(str (:index %) ". " (:title %)) (take 5 work)))
             ". Complete and verify them via `plan {action: \"complete\"}` (or `skip` if obsolete) before finishing, "
             "or call `plan {action: \"clear\"}` if the plan was intentionally abandoned.")))))

(defn render-plan-card-html [plan]
  (progress/render-plan-card-html plan))

(defn plan-state-block [session-id]
  (progress/state-block (load-plan session-id)))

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

(defn suggest-verify-cmd
  "Build a targeted `bb -e` test command from CodeGraph-ranked test file paths."
  [test-files]
  (let [nss (->> test-files
                 (filter #(and (string? %) (str/starts-with? % "test/") (str/ends-with? % ".clj")))
                 distinct
                 (mapv #(-> %
                            (str/replace #"^test/" "")
                            (str/replace #"\.clj$" "")
                            (str/replace "/" ".")
                            (str/replace "_" "-"))))]
    (when (seq nss)
      (str "bb -e '(require (quote [clojure.test :as t]) "
           (str/join " " (map #(str "(quote [" % "])") nss))
           ") (let [r (t/run-tests "
           (str/join " " (map #(str "(quote " % ")") nss))
           ")] (System/exit (+ (:fail r) (:error r))))'"))))

(defn init-plan!
  ([session-id title steps] (init-plan! session-id title steps {}))
  ([session-id title steps {:keys [verify-all-cmd max-resumes may-touch cwd]
                            :or {max-resumes default-max-resumes}}]
   (let [clean-steps (->> steps (keep-indexed normalize-step)
                          (map-indexed (fn [i st] (assoc st :index (inc i)))) vec)
         clean-globs (->> (or may-touch []) (map #(str/trim (str %))) (remove str/blank?) distinct vec)
         auto-verify (when (and (str/blank? (str (or verify-all-cmd ""))) (seq clean-globs) cwd)
                       (try
                         (when-let [analyze (requiring-resolve 'bb-agent.graph-changes/analyze)]
                           (suggest-verify-cmd (:tests (analyze {:root cwd :mode :combined}))))
                         (catch Exception e
                           (binding [*out* *err*]
                             (println "[plan] auto-verify suggest skipped:" (.getMessage e)))
                           nil)))
         effective-verify (or (when (and (string? verify-all-cmd) (not (str/blank? verify-all-cmd)))
                                verify-all-cmd)
                              auto-verify)
         record (cond-> {:session/id (safe-session-id session-id)
                         :title (str/trim (str (or title "Session Plan")))
                         :status :active
                         :created-at (System/currentTimeMillis)
                         :resume-count 0
                         :max-resumes (max 1 (long (or max-resumes default-max-resumes)))
                         :steps clean-steps}
                  effective-verify
                  (assoc :verify-all-cmd effective-verify)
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
                     (not (progress/terminal-step? d)))))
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
  (let [p (load-plan session-id)]
    (if-not (progress/all-steps-terminal? p)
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

(defn- apply-step-done [st now verify-cmd note]
  (let [dur (when (:started-at st) (max 0 (- now (long (:started-at st)))))]
    (cond-> (assoc st :status :done :completed-at now)
      (some? dur) (assoc :duration-ms dur)
      verify-cmd (assoc :verified-by verify-cmd)
      note (assoc :note note))))

(defn- mark-step-done! [session-id step-idx verify-cmd note]
  (let [now (System/currentTimeMillis)]
    (update-step! session-id step-idx
                  #(apply-step-done % now verify-cmd note))))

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

;; ── Turn-Compression Batch & Advance Transitions (delegated to plan_batch) ──

(defn- batch-ops []
  {:load-plan load-plan :plan-file plan-file :unsatisfied-deps unsatisfied-deps
   :run-verify-cmd run-verify-cmd :apply-step-done apply-step-done
   :maybe-step-checkpoint! maybe-step-checkpoint! :archive-plan-snapshot! archive-plan-snapshot!})

(defn advance-step! [session-id opts]
  (plan-batch/advance-step! (batch-ops) session-id opts))

(defn batch-update-steps! [session-id updates]
  (plan-batch/batch-update-steps! (batch-ops) session-id updates))

;; ── Auto-Resume Discovery & Prompt Builder (Gap A) ───────────────────────────

(defn resumable-plans
  "Return active plans with unfinished steps or verification, below their resume limit."
  []
  (let [pdir (plans-dir)]
    (if-not (fs/directory? pdir)
      []
      (->> (fs/glob pdir "*.edn")
           (keep #(aio/read-edn-safe % nil))
           (filter (fn [p]
                     (and (= :active (:status p))
                          (seq (progress/remaining-work p))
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
          nxt (first (progress/unfinished-steps p))]
      (str "Resume active plan \"" (:title p) "\" (resume "
           (long (or (:resume-count p) 0)) "/" (long (or (:max-resumes p) default-max-resumes)) "). "
           (when (seq done)
             (str "Completed: " (str/join ", " (map :title done)) ". "))
           (when nxt
             (str "Next unfinished step: #" (:index nxt) " " (:title nxt) ". "))
           (if (progress/awaiting-verification? p)
             progress/verification-next-action
             "Continue and verify via `plan {action: \"complete\"}`.")))))

(defn- emit-plan! [cfg event]
  (when-let [emit (:status/emit cfg)]
    (try (emit event)
         (catch Exception e
           (when-not (str/includes? (.getName (class e)) "RejectedExecutionException")
             (binding [*out* *err*]
               (println "[plan] status emit failed:" (.getMessage e))))))))

(defn run-plan-tool
  "Execute a `plan` tool request and return a standard tool result map."
  [{:keys [action title steps step step_id verify_cmd verify_all_cmd note result reason rollback_on_fail depends_on updates]} cfg]
  (let [sid (or (:session/id cfg) "default")
        act (str/lower-case (str/replace (str (or action "status")) "-" "_"))]
    (case act
      "init"
      (if (and (sequential? steps) (seq steps))
        (let [p (init-plan! sid title steps {:verify-all-cmd verify_all_cmd})]
          (emit-plan! cfg {:status :plan/update :plan p})
          (graph-advice/advise-plan
           {:tool/name "plan" :status :ok :executed? true :plan p} (:cwd cfg) steps))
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
        {:tool/name "plan" :status :error :executed? false :error/message "plan complete requires integer :step"})
      "skip"
      (if (integer? step)
        (let [res (skip-step! sid step {:reason reason :cwd (:cwd cfg)})]
          (when (:plan res) (emit-plan! cfg {:status :plan/update :plan (:plan res)}))
          (if (:ok res)
            {:tool/name "plan" :status :ok :executed? true :plan (:plan res)}
            {:tool/name "plan" :status :error :executed? false :error/message (:error res)}))
        {:tool/name "plan" :status :error :executed? false :error/message "plan skip requires integer :step"})
      "add_step"
      (let [res (add-step! sid title {:depends-on depends_on})]
        (if (:ok res)
          (do (emit-plan! cfg {:status :plan/update :plan (:plan res)})
              {:tool/name "plan" :status :ok :executed? true :plan (:plan res)})
          {:tool/name "plan" :status :error :executed? false :error/message (:error res)}))
      "verify_all"
      (if (progress/awaiting-verification? (load-plan sid))
        (let [{:keys [ok plan error verify-all]} (finalize-if-complete! sid (:cwd cfg))]
          (emit-plan! cfg {:status :plan/update :plan plan})
          (cond-> {:tool/name "plan" :status (if ok :ok :error) :executed? true :plan plan :verify-all verify-all}
            error (assoc :error/message error)))
        {:tool/name "plan" :status :error :executed? false :error/message "No active plan awaiting whole-plan verification"})
      "advance"
      (plan-batch/run-advance-tool! (batch-ops) emit-plan! sid {:step step :step_id step_id :note note :result result :verify_cmd verify_cmd} cfg)
      "batch_update" (plan-batch/run-batch-update-tool! (batch-ops) emit-plan! sid updates cfg)
      "status" {:tool/name "plan" :status :ok :executed? true :plan (load-plan sid)}
      "clear" (assoc (clear-plan! sid) :tool/name "plan" :status :ok :executed? true)
      {:tool/name "plan" :status :error :executed? false :error/message (str "Unknown plan action: " action)})))

(defn -main [& args]
  (let [[cmd sid] args]
    (case cmd
      "active" (doseq [p (resumable-plans)]
                 (println (str (:session/id p) " — " (:title p)
                               (if (progress/awaiting-verification? p) " (awaiting whole-plan verification)"
                                   (str " (" (count (progress/unfinished-steps p)) " remaining)")))))
      "archive" (doseq [p (list-archived-plans 20)]
                  (println (str (:session/id p) " — " (:title p) " [" (name (or (:status p) :completed)) "]")))
      "show" (println (or (some-> (load-plan (or sid "default")) pr-str) "(no plan)"))
      (println (str "Active resumable plans: " (count (resumable-plans)) " | Archived plans: " (count (list-archived-plans 50)))))))
