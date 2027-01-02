(ns bb-agent.plan-batch
  "Turn-compression batch & advance transitions for Plan Engine v2 (ADR 0332).

   Separated from `bb-agent.plan` so `plan.clj` stays under the 500-LOC ceiling
   with zero circular dependencies (all persistence/verify hooks are passed in
   via `ops`)."
  (:require [bb-agent.atomic-io :as aio]
            [bb-agent.plan-progress :as progress]
            [bb-agent.plan-verify :as plan-verify]
            [clojure.string :as str]))

(def max-batch-updates 12)

(defn- next-ready-step [plan unsatisfied-deps]
  (first (filter (fn [st]
                   (and (= :pending (:status st))
                        (empty? (unsatisfied-deps plan st))))
                 (:steps plan))))

(defn advance-step!
  "Complete the active `:in-progress` step (or explicit `:step-idx`) with optional
   `:note`/`:result` and automatically start the next ready `:pending` step whose
   `:depends-on` are satisfied, in ONE atomic save."
  [{:keys [load-plan plan-file unsatisfied-deps run-verify-cmd
           apply-step-done maybe-step-checkpoint! archive-plan-snapshot!]}
   session-id
   {:keys [step-idx note result verify-cmd cwd auto-checkpoint?]
    :or {auto-checkpoint? true}}]
  (if-let [p (load-plan session-id)]
    (let [target (if (integer? step-idx)
                   (first (filter #(= (long step-idx) (long (:index %))) (:steps p)))
                   (first (filter #(= :in-progress (:status %)) (:steps p))))
          effective-note (or note result)]
      (cond
        (and (integer? step-idx) (nil? target))
        {:error (str "Unknown plan step: " step-idx)}

        (nil? target)
        {:error "No active in_progress step to advance (pass :step_id or start a step first)"}

        (seq (unsatisfied-deps p target))
        {:error (str "Step " (:index target) " blocked by unfinished dependency step(s): "
                     (str/join ", " (unsatisfied-deps p target)))}

        :else
        (let [v (when (and (string? verify-cmd) (not (str/blank? verify-cmd)))
                  (run-verify-cmd verify-cmd cwd (:verify-timeout-ms p)))]
          (if (and v (not (:ok? v)))
            {:error (str "Verification failed (exit " (:exit v) "): "
                         (plan-verify/failure-detail v))
             :verify v}
            (let [now (System/currentTimeMillis)
                  t-idx (long (:index target))
                  done-step (apply-step-done target now (when v verify-cmd) effective-note)
                  after-done (update p :steps
                                     (fn [steps]
                                       (mapv #(if (= t-idx (long (:index %))) done-step %) steps)))
                  nxt (next-ready-step after-done unsatisfied-deps)
                  cp-id (when (and nxt auto-checkpoint?)
                          (maybe-step-checkpoint! session-id (:index nxt) cwd))
                  started-step (when nxt
                                 (cond-> (assoc nxt :status :in-progress :started-at now)
                                   cp-id (assoc :checkpoint-id cp-id)))
                  complete-plan? (and (nil? started-step)
                                      (progress/all-steps-terminal? after-done)
                                      (nil? (:verify-all-cmd after-done)))
                  saved (aio/update-edn!
                         (plan-file session-id) nil
                         (fn [cur]
                           (when (map? cur)
                             (let [s-idx (when started-step (long (:index started-step)))
                                   updated (update cur :steps
                                                   (fn [steps]
                                                     (mapv (fn [st]
                                                             (cond
                                                               (= t-idx (long (:index st))) done-step
                                                               (and s-idx (= s-idx (long (:index st)))) started-step
                                                               :else st))
                                                           steps)))]
                               (if complete-plan?
                                 (assoc updated :status :completed :completed-at now)
                                 updated)))))]
              (when complete-plan?
                (archive-plan-snapshot! saved))
              (cond-> {:ok true
                       :plan saved
                       :completed-step done-step
                       :started-step started-step
                       :all-done? (nil? started-step)}
                v (assoc :verify v)))))))
    {:error "No active plan for this session"}))

(defn- normalize-batch-status [raw]
  (when (some? raw)
    (case (-> (if (keyword? raw) (name raw) (str raw))
              str/trim str/lower-case (str/replace "-" "_"))
      "done" :done
      "in_progress" :in-progress
      "skipped" :skipped
      "failed" :failed
      nil)))

(defn- coerce-step-id
  "The 1-based step number, or nil when `raw` is not one.

   The provider hands `:step_id` through JSON, so a step number arrives as the
   string \"1\" often enough that refusing it costs a whole round for a
   one-character fix. A numeric string IS a step number; anything else still
   fails, and the failure names the working form."
  [raw]
  (cond
    (integer? raw) raw
    (and (string? raw) (re-matches #"[+-]?\d+" (str/trim raw)))
    (try (Long/parseLong (str/trim raw)) (catch Exception _ nil))
    :else nil))

(defn- apply-single-batch-update [{:keys [unsatisfied-deps apply-step-done]} plan raw-u now]
  (if-not (map? raw-u)
    {:error "Each batch_update entry must be a map with :step_id and :status"}
    (let [raw-id (or (:step_id raw-u) (:step-id raw-u) (:step raw-u)
                     (get raw-u "step_id") (get raw-u "step"))
          step-idx (coerce-step-id raw-id)
          raw-status (or (:status raw-u) (get raw-u "status"))
          status (normalize-batch-status raw-status)
          note (or (:note raw-u) (get raw-u "note"))
          reason (or (:reason raw-u) (get raw-u "reason"))]
      (cond
        (nil? step-idx)
        {:error (str "batch_update entry requires an integer :step_id (got " (pr-str raw-id) ") "
                     "-- pass the 1-based step number as a JSON number, e.g. "
                     "{:step_id 1 :status \"done\"}")}

        (nil? status)
        {:error (str "batch_update invalid :status " (pr-str raw-status)
                     " (expected done, in_progress, skipped, or failed)")}

        :else
        (let [idx (long step-idx)
              target (first (filter #(= idx (long (:index %))) (:steps plan)))]
          (cond
            (nil? target)
            {:error (str "Unknown plan step: " idx)}

            (and (contains? #{:done :in-progress} status)
                 (seq (unsatisfied-deps plan target)))
            {:error (str "Step " idx " blocked by unfinished dependency step(s): "
                         (str/join ", " (unsatisfied-deps plan target)))}

            :else
            (let [updated-step
                  (case status
                    :done (apply-step-done target now nil note)
                    :in-progress (cond-> (assoc target :status :in-progress :started-at now)
                                   note (assoc :note note))
                    :skipped (cond-> (assoc target :status :skipped :skipped-at now)
                               (or reason note) (assoc :skip-reason (str (or reason note)))
                               note (assoc :note note))
                    :failed (cond-> (-> target
                                        (assoc :status :failed :failed-at now)
                                        (update :fail-count (fnil inc 0)))
                              note (assoc :note note)))]
              {:plan (update plan :steps
                             (fn [steps]
                               (mapv #(if (= idx (long (:index %))) updated-step %) steps)))})))))))

(defn batch-update-steps!
  "Apply up to 12 step status transitions sequentially in memory with full DAG/status
   validation, persisting ONCE."
  [{:keys [load-plan plan-file archive-plan-snapshot!] :as ops} session-id updates]
  (cond
    (or (not (sequential? updates)) (empty? updates))
    {:error "plan batch_update requires a non-empty :updates vector"}

    (> (count updates) max-batch-updates)
    {:error (str "plan batch_update supports at most " max-batch-updates
                 " updates per call (got " (count updates) ")")}

    :else
    (if-let [p (load-plan session-id)]
      (let [now (System/currentTimeMillis)
            res (reduce (fn [acc u]
                          (let [r (apply-single-batch-update ops (:plan acc) u now)]
                            (if (:error r) (reduced r) r)))
                        {:plan p}
                        updates)]
        (if (:error res)
          res
          (let [next-plan (:plan res)
                complete-plan? (and (progress/all-steps-terminal? next-plan)
                                    (nil? (:verify-all-cmd next-plan)))
                final-steps (:steps next-plan)
                saved (aio/update-edn!
                       (plan-file session-id) nil
                       (fn [cur]
                         (when (map? cur)
                           (cond-> (assoc cur :steps final-steps)
                             complete-plan? (assoc :status :completed :completed-at now)))))]
            (when complete-plan?
              (archive-plan-snapshot! saved))
            {:ok true
             :batch? true
             :applied (count updates)
             :plan saved})))
      {:error "No active plan for this session"})))

(defn run-advance-tool!
  "Tool-level wrapper for `plan` action `advance`."
  [ops emit-plan! sid {:keys [step step_id note result verify_cmd]} cfg]
  (let [res (advance-step! ops sid {:step-idx (or step_id step)
                                    :note note :result result :verify-cmd verify_cmd
                                    :cwd (:cwd cfg)
                                    :auto-checkpoint? (not (false? (:plan/auto-checkpoint? cfg)))})]
    (if (:ok res)
      (do (emit-plan! cfg {:status :plan/update :plan (:plan res)})
          (cond-> {:tool/name "plan" :status :ok :executed? true
                   :plan (:plan res) :completed-step (:completed-step res)
                   :started-step (:started-step res) :all-done? (:all-done? res)}
            (:verify res) (assoc :verify (:verify res))))
      (cond-> {:tool/name "plan" :status :error :executed? false :error/message (:error res)}
        (:verify res) (assoc :verify (:verify res))))))

(defn run-batch-update-tool!
  "Tool-level wrapper for `plan` action `batch_update`."
  [ops emit-plan! sid updates cfg]
  (let [res (batch-update-steps! ops sid updates)]
    (if (:ok res)
      (do (emit-plan! cfg {:status :plan/update :plan (:plan res)})
          {:tool/name "plan" :status :ok :executed? true
           :batch? true :applied (:applied res) :plan (:plan res)})
      {:tool/name "plan" :status :error :executed? false :error/message (:error res)})))
