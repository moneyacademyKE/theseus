(ns bb-agent.dream-branch
  "Isolated BloodDB branch-review-merge workflow for Dream consolidation.

  Every consolidation write runs on an ephemeral BloodDB branch, passes
  `blooddb review` and guarded `blooddb merge --json-fields`, and drops the
  branch on both success and failure so `main` never observes partial or
  invariant-violating state."
  (:require [bb-agent.blood-db :as bdb]))

(defn- lock-flags [{:keys [lock-timeout-ms]
                    :or {lock-timeout-ms bdb/default-lock-timeout-ms}}]
  (if (some? lock-timeout-ms)
    ["--lock-timeout-ms" (str lock-timeout-ms)]
    []))

(defn- append-asserts [argv asserts]
  (reduce (fn [acc pred]
            (into acc ["--assert" (str pred)]))
          argv
          asserts))

(defn branch-drop-args
  "Pure argv builder for `blooddb branch DB drop BRANCH`."
  ([db-path branch-name] (branch-drop-args db-path branch-name {}))
  ([db-path branch-name opts]
   (into (lock-flags opts) ["branch" (str db-path) "drop" (str branch-name)])))

(defn review-args
  "Pure argv builder for `blooddb review DB BRANCH`."
  ([db-path branch-name] (review-args db-path branch-name {}))
  ([db-path branch-name {:keys [overlap-threshold no-dangling-edges? asserts] :as opts}]
   (-> (into (lock-flags opts) ["review" (str db-path) (str branch-name)])
       (cond-> (some? overlap-threshold) (into ["--overlap-threshold" (str overlap-threshold)])
               no-dangling-edges? (conj "--no-dangling-edges"))
       (append-asserts asserts))))

(defn guarded-merge-args
  "Pure argv builder for `blooddb merge DB BRANCH` with safety gates."
  ([db-path branch-name] (guarded-merge-args db-path branch-name {}))
  ([db-path branch-name {:keys [json-fields? no-dangling-edges? dry-run? asserts] :as opts}]
   (-> (into (lock-flags opts) ["merge" (str db-path) (str branch-name)])
       (cond-> json-fields? (conj "--json-fields")
               no-dangling-edges? (conj "--no-dangling-edges")
               dry-run? (conj "--dry-run"))
       (append-asserts asserts))))

(defn branch-drop!
  "Drop an ephemeral BloodDB branch."
  ([db-path branch-name] (branch-drop! db-path branch-name {}))
  ([db-path branch-name opts]
   (bdb/run-cmd! (branch-drop-args db-path branch-name opts) opts)))

(defn review-branch
  "Run `blooddb review` on `branch-name` against `main`."
  ([db-path branch-name] (review-branch db-path branch-name {}))
  ([db-path branch-name opts]
   (bdb/run-cmd! (review-args db-path branch-name opts) opts)))

(defn guarded-merge!
  "Run `blooddb merge` on `branch-name` into `main` with optional invariant gates."
  ([db-path branch-name] (guarded-merge! db-path branch-name {}))
  ([db-path branch-name opts]
   (bdb/run-cmd! (guarded-merge-args db-path branch-name opts) opts)))

(defn- safe-drop! [db-path branch-name opts]
  (try
    (branch-drop! db-path branch-name opts)
    (catch Throwable _ nil)))

(defn with-dream-branch!
  "Execute `(write-fn db-path branch-name)` inside an isolated BloodDB branch,
  review the diff, and merge into `main` through guarded invariant checks.

  Always drops the ephemeral branch on completion, dry-run, gate rejection, or
  thrown exception. Returns `{:skipped? true :reason :no-blooddb}` when BloodDB
  is unavailable or `db-path` does not exist."
  ([write-fn]
   (with-dream-branch! (bdb/default-db-path) {} write-fn))
  ([db-path write-fn]
   (with-dream-branch! db-path {} write-fn))
  ([db-path {:keys [branch-name dry-run? overlap-threshold no-dangling-edges? asserts]
             :or {overlap-threshold 0.85
                  no-dangling-edges? true}
             :as opts} write-fn]
   (if (or (not (bdb/available? opts))
           (not (bdb/db-exists? db-path)))
     {:skipped? true :reason :no-blooddb}
     (let [branch (or branch-name (str "dream-" (System/currentTimeMillis)))
           created (bdb/branch-create! db-path branch opts)]
       (if-not (:ok? created)
         {:ok? false
          :rolled-back? false
          :branch branch
          :error (:err created)}
         (let [write-err (try
                           (write-fn db-path branch)
                           nil
                           (catch Throwable t
                             (safe-drop! db-path branch opts)
                             (or (.getMessage t) (str t))))]
           (if write-err
             {:ok? false
              :rolled-back? true
              :branch branch
              :error write-err}
             (let [rev (review-branch db-path branch
                                      (assoc opts
                                             :overlap-threshold overlap-threshold
                                             :no-dangling-edges? no-dangling-edges?
                                             :asserts asserts))]
               (if dry-run?
                 (let [mp (guarded-merge! db-path branch
                                          (assoc opts
                                                 :json-fields? true
                                                 :no-dangling-edges? no-dangling-edges?
                                                 :dry-run? true
                                                 :asserts asserts))]
                   (safe-drop! db-path branch opts)
                   (cond-> {:ok? (boolean (:ok? mp))
                            :dry-run? true
                            :branch branch
                            :review (:data rev)
                            :merge-preview (:data mp)}
                     (not (:ok? mp)) (assoc :error (:err mp))))
                 (let [m (guarded-merge! db-path branch
                                         (assoc opts
                                                :json-fields? true
                                                :no-dangling-edges? no-dangling-edges?
                                                :asserts asserts))]
                   (safe-drop! db-path branch opts)
                   (if (:ok? m)
                     {:ok? true
                      :merged? true
                      :branch branch
                      :review (:data rev)
                      :merge (:data m)}
                     {:ok? false
                      :rolled-back? true
                      :branch branch
                      :review (:data rev)
                      :error (:err m)})))))))))))

(defn record-summary!
  "Write `dream/latest` and `dream/<at-ms>` into `db-path` via an isolated
  BloodDB dream branch. Honors `:dry-run?`."
  ([summary] (record-summary! (bdb/default-db-path) summary {}))
  ([db-path summary opts]
   (let [now (:dream/at-ms summary)
         doc {:at_ms now
              :cutoff_ms (:dream/cutoff-ms summary)
              :dry_run (boolean (:dream/dry-run? summary))
              :sessions_scanned (:dream/sessions-scanned summary)
              :turns_scanned (:dream/turns-scanned summary)
              :taste_signals (:dream/taste-signals summary)
              :taste_recorded (:dream/taste-recorded summary)
              :taste_pruned (:dream/taste-pruned summary)
              :cryst_pruned (:dream/cryst-pruned summary)
              :sessions_compacted (:dream/sessions-compacted summary)
              :taste_synced (boolean (:dream/taste-synced? summary))
              :cryst_synced (boolean (:dream/cryst-synced? summary))}
         ops [{:op "put" :id "dream/latest" :doc doc}
              {:op "put" :id (str "dream/" now) :doc doc}]]
     (with-dream-branch!
       db-path
       (assoc opts :dry-run? (boolean (:dry-run? opts)))
       (fn [db branch]
         (let [res (bdb/batch! db ops (assoc opts :branch branch))]
           (when-not (:ok? res)
             (throw (ex-info (str "dream branch batch write failed: " (:err res))
                             {:result res})))))))))
