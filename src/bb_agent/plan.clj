(ns bb-agent.plan
  "Slim, file-backed interactive session plan and mechanical plan gate.
   Persists per-session plans under state/plans/<session-id>.edn via
   bb-agent.atomic-io and supports optional shell verification commands
   on step completion (Ralph-style ground-truth checks)."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.session :as session]
            [bb-agent.time-travel :as time-travel]
            [clojure.string :as str]))

(def ^:private gated-tools
  #{"write_file" "edit_file" "shell" "launch_goal" "spawn_subagent"})

;; Encoding lives in one place. A second copy here drifted from session.clj's.
(def ^:private safe-session-id session/safe-session-id)

(defn plan-file [session-id]
  (fs/path (config/home) "state" "plans" (str (safe-session-id session-id) ".edn")))

(defn load-plan [session-id]
  (when-not (str/blank? (str (or session-id "")))
    (aio/read-edn-safe (plan-file session-id) nil)))

(defn has-active-plan? [session-id]
  (let [p (load-plan session-id)]
    (boolean (and (map? p) (= :active (:status p)) (seq (:steps p))))))

(defn incomplete-steps
  "Return unfinished steps (`:pending` / `:in-progress`) for an active plan, or nil."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when (= :active (:status p))
      (seq (remove #(= :done (:status %)) (:steps p))))))

(defn completion-gate-nudge
  "Build a crisp mechanical nudge when the model tries to finalize with unfinished plan steps."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when-let [rem (incomplete-steps session-id)]
      (str "Active plan \"" (:title p) "\" still has " (count rem)
           " unfinished step(s): "
           (str/join "; " (map #(str (:index %) ". " (:title %)) (take 5 rem)))
           ". Complete and verify them via `plan {action: \"complete\"}` before finishing, "
           "or call `plan {action: \"clear\"}` if the plan was intentionally abandoned."))))

(defn- esc-html [s]
  (-> (str (or s ""))
      (str/replace "&" "&amp;")
      (str/replace "<" "&lt;")
      (str/replace ">" "&gt;")))

(defn render-plan-card-html
  "Render a clean, live Telegram HTML checklist card for `plan` (ADR 0136)."
  [plan]
  (when (map? plan)
    (let [steps (vec (or (:steps plan) []))
          total (count steps)
          done-count (count (filter #(= :done (:status %)) steps))
          archived? (or (= :completed (:status plan)) (and (pos? total) (= done-count total)))
          header (str "<b>" (if archived? "✅ " "📋 ") (esc-html (:title plan)) "</b>")
          lines (map (fn [{:keys [title status]}]
                       (case status
                         :done (str "☑️ " (esc-html title))
                         :in-progress (str "⏳ <b>" (esc-html title) "</b>")
                         (str "⬜ " (esc-html title))))
                     steps)
          footer (if archived?
                   "<i>Plan completed and archived.</i>"
                   (str "<i>" done-count "/" total " steps completed</i>"))]
      (str header "\n" (str/join "\n" lines) "\n" footer))))

(defn plan-state-block
  "Render a compact harness-written `## PLAN STATE (harness)` block for
   injection into the system prompt when the session has an active plan."
  [session-id]
  (when-let [p (load-plan session-id)]
    (when (and (= :active (:status p)) (seq (:steps p)))
      (str "## PLAN STATE (harness)\n"
           "Title: " (:title p) "\n"
           (str/join "\n"
                     (map (fn [{:keys [index title status]}]
                            (str "[" (name (or status :pending)) "] " index ". " title))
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

(defn init-plan! [session-id title steps]
  (let [clean-steps (->> steps
                         (map #(str/trim (str %)))
                         (remove str/blank?)
                         (map-indexed (fn [idx text]
                                        {:index (inc idx)
                                         :title text
                                         :status :pending}))
                         vec)
        ;; :session/id is an IDENTITY: stored verbatim, never the filesystem
        ;; encoding. plan-file already encodes on its own. Storing the encoded
        ;; form here would hand every reader back a rewritten id — the same
        ;; defect shape as putting one on the wire.
        record {:session/id (or (not-empty (str session-id)) "default")
                :title (str/trim (str (or title "Session Plan")))
                :status :active
                :created-at (System/currentTimeMillis)
                :steps clean-steps}]
    (aio/write-private-file! (plan-file session-id) (pr-str record))
    record))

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
   (let [cp-id (when auto-checkpoint?
                 (maybe-step-checkpoint! session-id step-idx cwd))]
     (update-step! session-id step-idx
                   #(cond-> (assoc % :status :in-progress :started-at (System/currentTimeMillis))
                      cp-id (assoc :checkpoint-id cp-id))))))

(defn- mark-step-done! [session-id step-idx verify-cmd note]
  (let [f-path (plan-file session-id)]
    (aio/update-edn!
     f-path nil
     (fn [p]
       (when (map? p)
         (let [steps' (mapv (fn [st]
                              (if (= (long step-idx) (long (:index st)))
                                (cond-> (assoc st :status :done :completed-at (System/currentTimeMillis))
                                  verify-cmd (assoc :verified-by verify-cmd)
                                  note (assoc :note note))
                                st))
                            (:steps p))
               all-done? (and (seq steps') (every? #(= :done (:status %)) steps'))]
           (cond-> (assoc p :steps steps')
             all-done? (assoc :status :completed :completed-at (System/currentTimeMillis)))))))))

(defn complete-step! [session-id step-idx {:keys [verify-cmd cwd note rollback-on-fail?]}]
  (if-let [p (load-plan session-id)]
    (if-let [target-step (first (filter #(= (long step-idx) (long (:index %))) (:steps p)))]
      (if (and (string? verify-cmd) (not (str/blank? verify-cmd)))
        (let [v (run-verify-cmd verify-cmd cwd)]
          (if (:ok? v)
            {:ok true
             :plan (mark-step-done! session-id step-idx verify-cmd note)
             :verify v}
            (let [fail-count (inc (long (or (:fail-count target-step) 0)))
                  updated-p (update-step! session-id step-idx #(assoc % :fail-count fail-count))
                  cp-id (:checkpoint-id target-step)
                  rb (when (and rollback-on-fail? cp-id (string? cwd) (fs/directory? cwd))
                       (try (time-travel/restore-step! session-id cwd cp-id)
                            (catch Exception e
                              (binding [*out* *err*]
                                (println "[plan] auto-rollback failed:" (.getMessage e)))
                              {:ok? false})))
                  escalate? (>= fail-count 2)]
              (cond-> {:error (str "Verification failed (exit " (:exit v) "): "
                                   (str/trim (str (:stderr v) " " (:stdout v))))
                       :plan updated-p
                       :verify v
                       :fail-count fail-count}
                (:ok? rb) (assoc :rolled-back? true :checkpoint-id cp-id)
                escalate? (assoc :escalate-recommended? true
                                 :hint "Step failed verification 2+ times — escalate model tier or reframe approach.")))))
        {:ok true
         :plan (mark-step-done! session-id step-idx nil note)})
      {:error (str "Unknown plan step: " step-idx)})
    {:error "No active plan for this session"}))

(defn clear-plan! [session-id]
  (let [p (plan-file session-id)]
    (when (fs/exists? p)
      (fs/delete p))
    {:cleared? true}))

(defn- emit-plan! [cfg event]
  (when-let [emit (:status/emit cfg)]
    (try (emit event)
         (catch Exception e
           (binding [*out* *err*]
             (println "[plan] status emit failed:" (.getMessage e)))))))

(defn run-plan-tool
  "Execute a `plan` tool request and return a standard tool result map."
  [{:keys [action title steps step verify_cmd note rollback_on_fail]} cfg]
  (let [sid (or (:session/id cfg) "default")
        act (str/lower-case (str (or action "status")))]
    (case act
      "init"
      (if (and (sequential? steps) (seq steps))
        (let [p (init-plan! sid title steps)]
          (emit-plan! cfg {:status :plan/update :plan p})
          {:tool/name "plan" :status :ok :executed? true :plan p})
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan init requires a non-empty :steps vector"})

      "start"
      (if (integer? step)
        (if-let [p (start-step! sid step {:cwd (:cwd cfg)
                                          :auto-checkpoint? (not (false? (:plan/auto-checkpoint? cfg)))})]
          (do (emit-plan! cfg {:status :plan/update :plan p})
              {:tool/name "plan" :status :ok :executed? true :plan p})
          {:tool/name "plan" :status :error :executed? false
           :error/message "No active plan for this session"})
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
            {:tool/name "plan" :status :ok :executed? true
             :plan (:plan res) :verify (:verify res)}
            (cond-> {:tool/name "plan" :status :error :executed? false
                     :error/message (:error res) :verify (:verify res)
                     :fail-count (:fail-count res)}
              (:rolled-back? res) (assoc :rolled-back? true :checkpoint-id (:checkpoint-id res))
              (:escalate-recommended? res) (assoc :escalate-recommended? true :hint (:hint res)))))
        {:tool/name "plan" :status :error :executed? false
         :error/message "plan complete requires integer :step"})

      "status"
      {:tool/name "plan" :status :ok :executed? true :plan (load-plan sid)}

      "clear"
      (assoc (clear-plan! sid) :tool/name "plan" :status :ok :executed? true)

      {:tool/name "plan" :status :error :executed? false
       :error/message (str "Unknown plan action: " action)})))
