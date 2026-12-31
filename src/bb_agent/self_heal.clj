(ns bb-agent.self-heal
  "Self-Healing Doctor Auto-Repair & Runtime Hygiene Engine (v1.29.0).

   Defaults strictly to dry-run diagnosis; when invoked with {:apply? true}
   or `--apply`, quarantines corrupt .edn state files to .corrupt-<ts>.bak
   before reinitializing clean schemas, sweeps expired Blackboard leases,
   cleans orphaned stale .lock files, ensures runtime dirs exist, and
   optionally replays dead-letter outbox messages."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.blackboard :as blackboard]
            [bb-agent.checkpoints :as checkpoints]
            [bb-agent.config :as config]
            [bb-agent.directives :as directives]
            [bb-agent.episodic :as episodic]
            [bb-agent.eval-harness :as eval-harness]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.retention :as retention]
            [bb-agent.session :as session]
            [bb-agent.session-ops :as session-ops]
            [bb-agent.state-hygiene :as state-hygiene]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(declare archive-stale-plans! reconcile-stale-sending-social-jobs! prune-terminal-social-jobs! compact-bloated-sessions!
         prune-tool-outputs-lru! heal-session-hygiene!)

(def ^:private known-edn-schemas
  [["state/review-queue.edn" []]
   ["state/episodic.edn" []]
   ["state/blackboard.edn" {:kv {} :leases {} :handoffs {} :mail []}]
   ["state/pending-turns.edn" {}]
   ["state/policy-profiles.edn" {}]
   ["state/policy-audit.edn" []]])

(def ^:private required-runtime-dirs
  ["state"
   "state/outbox"
   "state/orchestrator"
   "state/timelines"
   "state/evals"
   "state/recipe-runs"
   "state/tool-outputs"])

(def ^:private default-tool-output-ttl-ms (* 7 24 3600 1000))
(def ^:private default-recipe-run-ttl-ms (* 14 24 3600 1000))
(def ^:private default-timeline-ttl-ms (* 30 24 3600 1000))
(def ^:private default-pending-turn-idle-ms (* 30 60 1000))
(def default-max-log-bytes (* 2 1024 1024))
(def default-keep-log-bytes (* 256 1024))

(defn- oversized-logs [home max-bytes]
  (->> ["state" "logs"]
       (map #(fs/path home %))
       (filter fs/directory?)
       (mapcat #(fs/glob % "*.log"))
       (filter #(> (long (fs/size %)) (long max-bytes)))
       (map str)
       distinct
       sort
       vec))

(defn- trim-log-tail! [path keep-bytes]
  (let [f (java.io.File. (str path))
        len (.length f)
        keep (long keep-bytes)]
    (when (> len keep)
      (let [buf (byte-array keep)]
        (with-open [raf (java.io.RandomAccessFile. f "r")]
          (.seek raf (- len keep))
          (.readFully raf buf))
        (let [s (String. buf "UTF-8")
              nl (.indexOf s "\n")
              clean (if (and (>= nl 0) (< (inc nl) (count s)))
                      (subs s (inc nl))
                      s)]
          (spit f clean)
          true)))))

(defn- valid-edn-file? [path]
  (try
    (edn/read-string (slurp (str path)))
    {:ok? true}
    (catch Exception e
      {:ok? false :error (.getMessage e)})))

(defn- file-mtime-ms [path]
  (.toMillis (fs/last-modified-time path)))

(defn- policy-audit-retention
  [home now-ms retention-policy]
  (let [p (fs/path home "state" "policy-audit.edn")]
    (when (fs/regular-file? p)
      (try
        (let [rows (edn/read-string (slurp (str p)))]
          (when (sequential? rows)
            (assoc (retention/apply-retention rows now-ms (or retention-policy {}))
                   :path (str p))))
        (catch Exception e
          (binding [*out* *err*]
            (println (str "[self-heal] policy-audit read: " (.getMessage e))))
          nil)))))

(defn- stale-glob-files
  [home rel-dir glob-pat now-ms ttl-ms]
  (let [d (fs/path home rel-dir)]
    (if (fs/directory? d)
      (->> (fs/glob d glob-pat)
           (filter #(> (- (long now-ms) (file-mtime-ms %)) (long ttl-ms)))
           (mapv str)
           sort
           vec)
      [])))

(defn- pending-turn-staleness [now-ms boot?]
  ;; At boot the old owner is gone by design, and no worker has had a chance
  ;; to heartbeat. Apply the age and retry caps, not the live zombie policy.
  (cond-> {:now-ms now-ms :check-pid? (not boot?)}
    (not boot?) (assoc :max-idle-ms default-pending-turn-idle-ms)))

(defn stale-ephemeral-session-files
  "Names of the stale `cli-ephemeral-*.edn` session files under `sessions-dir`
   that `bb heal --apply` would delete.

   Always a dry-run: the name, symlink, regular-file and age guards all live
   in bb-agent.state-hygiene, so the report `bb heal` prints is produced by
   the same code that decides what is deletable. The returned names become
   `:fs/delete` directives (see `plan-fs-directives`), which is what actually
   removes them under `--apply`."
  ([sessions-dir] (stale-ephemeral-session-files sessions-dir {}))
  ([sessions-dir opts]
   (vec (:pruned (state-hygiene/prune-stale-ephemeral-sessions!
                  sessions-dir (assoc opts :dry-run? true))))))

(defn diagnose
  "Inspect ~/.theseus runtime state without mutating disk."
  ([] (diagnose {}))
  ([{:keys [stale-lock-ms tool-output-ttl-ms checkpoint-ttl-ms recipe-run-ttl-ms timeline-ttl-ms max-log-bytes now-ms retention-policy boot?]
     :or {stale-lock-ms 600000
          tool-output-ttl-ms default-tool-output-ttl-ms
          checkpoint-ttl-ms checkpoints/default-checkpoint-ttl-ms
          recipe-run-ttl-ms default-recipe-run-ttl-ms
          timeline-ttl-ms default-timeline-ttl-ms
          max-log-bytes default-max-log-bytes
          now-ms (System/currentTimeMillis)}}]
   (let [home (config/home)
         corrupt (vec (for [[rel _] known-edn-schemas
                            :let [p (str (fs/path home rel))]
                            :when (fs/regular-file? p)
                            :let [chk (valid-edn-file? p)]
                            :when (not (:ok? chk))]
                        p))
         state-dir (fs/path home "state")
         locks (if (fs/directory? state-dir)
                 (->> (fs/glob state-dir "**/*.lock")
                      (concat (fs/glob state-dir "*.lock"))
                      distinct
                      (filter #(> (- (long now-ms) (file-mtime-ms %)) (long stale-lock-ms)))
                      (mapv str)
                      sort
                      vec)
                 [])
         missing-dirs (vec (for [rel required-runtime-dirs
                                 :let [d (str (fs/path home rel))]
                                 :when (not (fs/directory? d))]
                             d))
         board (blackboard/bb-snapshot)
         expired-leases (reduce + 0 (for [[_ entries] (:leases board)
                                          e entries
                                          :when (<= (long (:expires-at e)) (long now-ms))]
                                      1))
         ret-plan (policy-audit-retention home now-ms retention-policy)
         reclaimable (if ret-plan
                       (+ (long (:bodies-stripped ret-plan 0))
                          (long (:records-dropped ret-plan 0)))
                       0)
         stale-outs (stale-glob-files home "state/tool-outputs" "*.txt" now-ms tool-output-ttl-ms)
         stale-cps (:expired (checkpoints/prune-stale-repos! {:apply? false :ttl-ms checkpoint-ttl-ms :now-ms now-ms}))
         stale-rrs (stale-glob-files home "state/recipe-runs" "*.edn" now-ms recipe-run-ttl-ms)
         stale-tls (stale-glob-files home "state/timelines" "*.edn" now-ms timeline-ttl-ms)
         stale-dead (:expired (outbox/prune-dead! {} {:apply? false :now-ms now-ms}))
         stale-trajs (:expired (eval-harness/prune-trajectories! {:apply? false :now-ms now-ms}))
         stale-pts (pending-turns/stale-entries (pending-turn-staleness now-ms boot?))
         stale-eph (stale-ephemeral-session-files (state-hygiene/sessions-dir home)
                                                 {:now-ms now-ms})
         big-logs (oversized-logs home max-log-bytes)
         sv-jobs-path (fs/path home "state" "social-video" "jobs.edn")
         sv-jobs (when (fs/regular-file? sv-jobs-path)
                   (aio/read-edn-safe (str sv-jobs-path) nil))
         ;; Only :sending can strand a job: the upload worker promotes it to
         ;; :unconfirmed and never back to :queued. :unconfirmed/:cancelled/
         ;; :failed/:sent are terminal by design — healing must not requeue a
         ;; possibly-delivered upload — so counting them as stuck reds the health
         ;; line forever and buries the one alarm this field exists to raise.
         sv-statuses (if (map? sv-jobs)
                       (frequencies (map (comp :status val) sv-jobs))
                       {})
         stuck-sv (long (get sv-statuses :sending 0))
         unconfirmed-sv (long (get sv-statuses :unconfirmed 0))]
     {:home (str home)
      :corrupt-edn corrupt
      :stale-locks locks
      :missing-dirs missing-dirs
      :expired-leases expired-leases
      :dead-letters (outbox/dead-count {})
      :stale-dead-letters stale-dead
      :stale-pending-turns stale-pts
      :stuck-social-video-jobs stuck-sv
      :unconfirmed-social-video-jobs unconfirmed-sv
      :stale-trajectories stale-trajs
      :stale-checkpoints stale-cps
      :stale-recipe-runs stale-rrs
      :stale-timelines stale-tls
      :stale-ephemeral-sessions stale-eph
      :oversized-logs big-logs
      :retention-reclaimable reclaimable
      :stale-tool-outputs stale-outs
      :healthy? (and (empty? corrupt) (empty? locks) (zero? expired-leases) (zero? stuck-sv))})))

(defn plan-fs-directives
  "Pure: translate a `diagnose` map into a vector of pure filesystem repair directives (ADR 0236)."
  [diag home now-ms]
  (let [schema-by-path (into {} (map (fn [[rel empty-val]] [(str (fs/path home rel)) empty-val])
                                     known-edn-schemas))]
    (vec
     (concat
      (for [d (:missing-dirs diag)]
        (directives/directive :fs/mkdir {:path d :tag :missing-dir}))
      (for [p (:corrupt-edn diag)]
        (directives/directive :fs/quarantine-and-init
                              {:path p :backup (str p ".corrupt-" now-ms ".bak")
                               :content (pr-str (get schema-by-path p {})) :tag :corrupt-edn}))
      (for [l (:stale-locks diag)]
        (directives/directive :fs/delete {:path l :tag :stale-lock}))
      (for [f (:stale-tool-outputs diag)]
        (directives/directive :fs/delete {:path f :tag :stale-tool-output}))
      (for [f (:stale-recipe-runs diag)]
        (directives/directive :fs/delete {:path f :tag :stale-recipe-run}))
      (for [f (:stale-timelines diag)]
        (directives/directive :fs/delete {:path f :tag :stale-timeline}))
      (for [nm (:stale-ephemeral-sessions diag)]
        (directives/directive :fs/delete
                              {:path (str (fs/path home "state" "sessions" nm))
                               :tag :stale-ephemeral-session}))))))

(defn heal!
  "Diagnose and optionally apply safe repairs (:apply? true to mutate)."
  ([] (heal! {}))
  ([{:keys [apply? stale-lock-ms tool-output-ttl-ms checkpoint-ttl-ms recipe-run-ttl-ms timeline-ttl-ms max-log-bytes keep-log-bytes now-ms replay-dead? purge-dead? retention-policy boot?]
     :or {apply? false
          stale-lock-ms 600000
          tool-output-ttl-ms default-tool-output-ttl-ms
          checkpoint-ttl-ms checkpoints/default-checkpoint-ttl-ms
          recipe-run-ttl-ms default-recipe-run-ttl-ms
          timeline-ttl-ms default-timeline-ttl-ms
          max-log-bytes default-max-log-bytes
          keep-log-bytes default-keep-log-bytes
          now-ms (System/currentTimeMillis)
          replay-dead? false
          purge-dead? false}}]
   (let [home (config/home)
         diag (diagnose {:stale-lock-ms stale-lock-ms
                         :tool-output-ttl-ms tool-output-ttl-ms
                         :checkpoint-ttl-ms checkpoint-ttl-ms
                         :recipe-run-ttl-ms recipe-run-ttl-ms
                         :timeline-ttl-ms timeline-ttl-ms
                         :max-log-bytes max-log-bytes
                         :now-ms now-ms
                         :retention-policy retention-policy
                         :boot? boot?})
         fs-plan (plan-fs-directives diag home now-ms)]
     (if-not apply?
       (assoc diag :applied? false :dry-run? true :directives fs-plan)
       (let [exec-r (directives/execute! fs-plan (directives/default-fs-handlers) {:dry-run? false})
             by-tag (group-by (fn [[d _]] (:tag d)) (map vector fs-plan (:results exec-r)))
             quarantined (mapv (comp :result second) (get by-tag :corrupt-edn))
             removed-locks (vec (keep (fn [[_ r]] (when (get-in r [:result :deleted?]) (get-in r [:result :path])))
                                      (get by-tag :stale-lock)))
             pruned-outs (vec (keep (fn [[_ r]] (when (get-in r [:result :deleted?]) (get-in r [:result :path])))
                                    (get by-tag :stale-tool-output)))
             pruned-cps (:pruned (checkpoints/prune-stale-repos! {:apply? true :ttl-ms checkpoint-ttl-ms :now-ms now-ms}))
             pruned-rrs (count (filter #(get-in (second %) [:result :deleted?]) (get by-tag :stale-recipe-run)))
             pruned-tls (count (filter #(get-in (second %) [:result :deleted?]) (get by-tag :stale-timeline)))
             pruned-eph (count (filter #(get-in (second %) [:result :deleted?])
                                       (get by-tag :stale-ephemeral-session)))
             pruned-dead (:pruned (outbox/prune-dead! {} {:apply? true :now-ms now-ms}))
             pruned-trajs (:pruned (eval-harness/prune-trajectories! {:apply? true :now-ms now-ms}))
             pruned-pts (pending-turns/prune-stale! (pending-turn-staleness now-ms boot?))
             trimmed-logs (count (keep #(when (fs/exists? %) (trim-log-tail! % keep-log-bytes))
                                       (:oversized-logs diag)))
             lease-sweep (blackboard/sweep-expired-leases! now-ms)
             ret-plan (policy-audit-retention home now-ms retention-policy)
             ret-summary (when (and ret-plan
                                    (pos? (+ (long (:bodies-stripped ret-plan 0))
                                             (long (:records-dropped ret-plan 0)))))
                           (aio/write-private-file! (:path ret-plan) (pr-str (vec (:kept ret-plan))))
                           {:bodies-stripped (:bodies-stripped ret-plan)
                            :records-dropped (:records-dropped ret-plan)})
             replayed (if (and replay-dead? (pos? (long (:dead-letters diag))))
                        (:replayed (outbox/replay-dead! {}))
                        0)
             purged-dead (if (and purge-dead? (pos? (long (outbox/dead-count {}))))
                           (:purged (outbox/purge-dead! {} {:apply? true}))
                           0)
             ;; The upload worker owns recovery. An interrupted or unconfirmed
             ;; upload might already be visible on Telegram; never requeue it.
             ep-cons (episodic/consolidate! {:now-ms now-ms})
             stale-plans (archive-stale-plans! {:now-ms now-ms})
             reconciled-sv (reconcile-stale-sending-social-jobs! {:now-ms now-ms})
             pruned-sv (prune-terminal-social-jobs!)
             compacted-sess (compact-bloated-sessions!)
             lru-outs (prune-tool-outputs-lru!)
             sess-hygiene (heal-session-hygiene!)]
         (cond-> {:applied? true
                  :dry-run? false
                  :created-dirs (:missing-dirs diag)
                  :quarantined quarantined
                  :removed-locks removed-locks
                  :pruned-tool-outputs (+ (count pruned-outs) (long (:deleted lru-outs 0)))
                  :pruned-checkpoints pruned-cps
                  :pruned-recipe-runs pruned-rrs
                  :pruned-timelines pruned-tls
                  :pruned-ephemeral-sessions pruned-eph
                  :pruned-dead-letters pruned-dead
                  :purged-dead-letters purged-dead
                  :pruned-pending-turns pruned-pts
                  :pruned-trajectories pruned-trajs
                  :trimmed-logs trimmed-logs
                  :swept-leases (long (:swept lease-sweep))
                  :episodic-consolidated ep-cons
                  :archived-stale-plans (:archived stale-plans)
                  :reconciled-social-sending (:reconciled reconciled-sv)
                  :pruned-social-jobs (:archived pruned-sv)
                  :compacted-sessions (:compacted compacted-sess)
                  :session-hygiene sess-hygiene
                  :replayed-dead replayed
                  :remaining-dead (outbox/dead-count {})}
           ret-summary (assoc :retention ret-summary)))))))

(defn archive-stale-plans!
  "Archive :active plans untouched for > `max-age-ms` (default 48h) so stale
   plans never pollute fresh chats or tick the stagnant-plan watchdog."
  ([] (archive-stale-plans! {}))
  ([{:keys [max-age-ms now-ms]
     :or {max-age-ms (* 48 60 60 1000)
          now-ms (System/currentTimeMillis)}}]
   (let [pdir (fs/path (config/home) "state" "plans")]
     (if-not (fs/directory? pdir)
       {:archived 0 :ids []}
       (let [cutoff (- (long now-ms) (long max-age-ms))
             archived (atom [])]
         (doseq [f (fs/glob (str pdir) "*.edn")]
           (let [p (aio/read-edn-safe (str f) nil)
                 mtime (.toMillis (fs/last-modified-time f))]
             (when (and (map? p) (= :active (:status p)) (< mtime cutoff))
               (aio/write-private-file!
                (str f)
                (pr-str (assoc p :status :archived :archived-reason :stale-48h
                               :archived-at (long now-ms))))
               (swap! archived conj (or (:session/id p) (fs/file-name f))))))
         {:archived (count @archived) :ids @archived})))))

(defn- parse-iso-ms [s]
  (when (and (string? s) (not (str/blank? s)))
    (try (.toEpochMilli (java.time.Instant/parse s))
         (catch java.time.format.DateTimeParseException e
           (binding [*out* *err*] (println "[self-heal] bad ISO timestamp:" (ex-message e)))
           nil))))

(defn reconcile-stale-sending-social-jobs!
  "Transition stale `:sending` social-video jobs older than `max-age-ms` (default 1h)
   to `:unconfirmed` (NEVER requeue — an interrupted upload may already be on Telegram)."
  ([] (reconcile-stale-sending-social-jobs! {}))
  ([{:keys [now-ms max-age-ms] :or {now-ms (System/currentTimeMillis) max-age-ms (* 3600 1000)}}]
   (let [jobs-path (str (fs/path (config/home) "state" "social-video" "jobs.edn"))
         cutoff (- (long now-ms) (long max-age-ms))]
     (if-not (fs/regular-file? jobs-path)
       {:reconciled 0}
       (let [jobs (aio/read-edn-safe jobs-path nil)]
         (if-not (map? jobs)
           {:reconciled 0}
           (let [n (atom 0)
                 updated (reduce-kv
                          (fn [acc k v]
                            (let [ts (or (parse-iso-ms (:sent-at v)) (parse-iso-ms (:started-at v)))]
                              (if (and (map? v) (= :sending (:status v)) ts (< ts cutoff))
                                (do (swap! n inc)
                                    (assoc acc k (assoc v :status :unconfirmed :reconciled-from :sending)))
                                (assoc acc k v))))
                          {} jobs)]
             (when (pos? @n) (aio/write-private-file! jobs-path (pr-str updated)))
             {:reconciled @n})))))))

(defn prune-terminal-social-jobs!
  "Archive excess terminal (:sent/:failed) social-video jobs beyond `keep-recent`
   into state/social-video/jobs-archive.edn so jobs.edn stays small and fast."
  ([] (prune-terminal-social-jobs! {}))
  ([{:keys [keep-recent] :or {keep-recent 50}}]
   (let [sv-dir (fs/path (config/home) "state" "social-video")
         jobs-path (str (fs/path sv-dir "jobs.edn"))
         archive-path (str (fs/path sv-dir "jobs-archive.edn"))]
     (if-not (fs/regular-file? jobs-path)
       {:kept 0 :archived 0}
       (let [jobs (aio/read-edn-safe jobs-path nil)]
         (if-not (map? jobs)
           {:kept 0 :archived 0}
           (let [terminal? (fn [[_ v]] (#{:sent :failed} (:status v)))
                 active (remove terminal? jobs)
                 term (->> (filter terminal? jobs)
                           (sort-by #(long (or (:since (val %)) 0)) #(compare %2 %1)))
                 keep-term (take (max 0 (long keep-recent)) term)
                 drop-term (drop (max 0 (long keep-recent)) term)]
             (if (empty? drop-term)
               {:kept (count jobs) :archived 0}
               (let [existing-arch (let [a (aio/read-edn-safe archive-path nil)]
                                     (if (map? a) a {}))
                     next-jobs (into {} (concat active keep-term))
                     next-arch (into existing-arch drop-term)]
                 (aio/write-private-file! archive-path (pr-str next-arch))
                 (aio/write-private-file! jobs-path (pr-str next-jobs))
                 {:kept (count next-jobs) :archived (count drop-term)})))))))))

(def prune-tool-outputs-lru! session-ops/prune-tool-outputs-lru!)
(def heal-session-hygiene! session-ops/heal-session-hygiene!)

(defn compact-bloated-sessions!
  "Losslessly compact any hot session file exceeding `max-bytes` (default 512 KB)
   by archiving raw tool payloads of turns older than `keep-full` (default 5, or
   1 when a file still exceeds 2 MB due to a few massive turns)."
  ([] (compact-bloated-sessions! {}))
  ([{:keys [max-bytes keep-full]
     :or {max-bytes (* 512 1024) keep-full 5}}]
   (let [sdir (fs/path (config/home) "state" "sessions")]
     (if-not (fs/directory? sdir)
       {:compacted 0 :results []}
       (let [results
             (vec
              (keep (fn [f]
                      (let [sz (fs/size f)]
                        (when (> sz (long max-bytes))
                          (let [sid (str/replace (fs/file-name f) #"\.edn$" "")
                                kf (if (> sz (* 2 1024 1024)) (min (long keep-full) 1) (long keep-full))]
                            (session/compact-session-file! sid {:keep-full kf})))))
                    (fs/glob (str sdir) "*.edn")))]
         {:compacted (count (filter :compacted? results))
          :results results})))))

(defn format-heal-report [res]
  (if (:applied? res)
    (let [trimmed (long (or (:trimmed-logs res) 0))
          pruned-dead (long (or (:pruned-dead-letters res) 0))
          purged-dead (long (or (:purged-dead-letters res) 0))
          pruned-pts (long (or (:pruned-pending-turns res) 0))
          pruned-eph (long (or (:pruned-ephemeral-sessions res) 0))]
      (str "🩺 **Self-Heal Applied** — quarantined=`" (count (:quarantined res)) "` corrupt EDN, "
           "swept=`" (:swept-leases res) "` expired lease(s), removed=`" (count (:removed-locks res))
           "` stale lock(s), created=`" (count (:created-dirs res)) "` dir(s)"
           (when (pos? trimmed) (str ", trimmed-logs=`" trimmed "`"))
           (when (pos? pruned-dead) (str ", pruned-dead-letters=`" pruned-dead "`"))
           (when (pos? purged-dead) (str ", purged-dead-letters=`" purged-dead "`"))
           (when (pos? pruned-pts) (str ", pruned-pending-turns=`" pruned-pts "`"))
           (when (pos? pruned-eph)
             (str ", pruned-ephemeral-sessions=`" pruned-eph "`"))
           "."))
    (let [big-logs (count (:oversized-logs res))
          stale-dead (long (or (:stale-dead-letters res) 0))
          stale-pts (count (:stale-pending-turns res))
          stuck-sv (long (or (:stuck-social-video-jobs res) 0))
          unconfirmed-sv (long (or (:unconfirmed-social-video-jobs res) 0))
          stale-eph (count (or (:stale-ephemeral-sessions res) []))]
      (str "🩺 **Self-Heal Dry-Run** (`--apply` to repair) — "
           "corrupt-edn=`" (count (:corrupt-edn res)) "`, "
           "stale-locks=`" (count (:stale-locks res)) "`, "
           "expired-leases=`" (:expired-leases res) "`, "
           "missing-dirs=`" (count (:missing-dirs res)) "`, "
           "dead-letters=`" (:dead-letters res) "`"
           (when (pos? big-logs) (str ", oversized-logs=`" big-logs "`"))
           (when (pos? stale-dead) (str ", stale-dead-letters=`" stale-dead "`"))
           (when (pos? stale-pts) (str ", stale-pending-turns=`" stale-pts "`"))
           (when (pos? stale-eph) (str ", stale-ephemeral-sessions=`" stale-eph "`"))
           (when (pos? stuck-sv) (str ", stuck-social-video-jobs=`" stuck-sv "`"))
           (when (pos? unconfirmed-sv)
             (str ", unconfirmed-social-video-jobs=`" unconfirmed-sv "` (terminal, never retried)"))
           "."))))

(defn -main [& args]
  (let [apply? (boolean (some #{"--apply"} args))
        replay? (boolean (some #{"--replay-dead"} args))
        purge? (boolean (some #{"--purge-dead"} args))
        res (heal! {:apply? apply? :replay-dead? replay? :purge-dead? purge?})]
    (println (format-heal-report res))))
