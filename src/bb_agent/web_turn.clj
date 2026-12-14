(ns bb-agent.web-turn
  "The deck's interactive turn lane — Telegram parity over HTTP.

  One engine, two transports. A compose box queues a job on a
  per-session FIFO lane (parallel across sessions, serialized within
  one session); the job runs the same core/run-turn! the
  Telegram poller runs, with two web-local seams: :status/emit appends
  flow entries to the job (the web's live tool ticker), and
  :approval/ask is the shared waiting-approver whose notify surface is
  the job itself. Approval decisions arrive as POSTs and resolve
  through the same state/approvals.edn the Telegram buttons write — a
  pending request is a fact about the turn, not about the channel.

  The durable record is the session file: finish-turn appends there
  under the same FileChannel lock the poller honors, so the web
  transcript and the Telegram history of a continued session are one
  history. Commands and skills route through the intake module's
  public dispatch, so both channels agree on what a command is."
  (:require [babashka.fs :as fs]
            [bb-agent.approval :as approval]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.session :as session]
            [bb-agent.session-lane :as session-lane]
            [bb-agent.telegram-flow :as flow]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.web-artifacts :as artifacts]
            [bb-agent.web-lane :as lane]
            [clojure.string :as str]))

(def jobs
  "Job registry: id -> job map. Public for tests (registering a
  synthetic job to pin approval decisions) — production writes flow
  through submit-turn!/run-job! only."
  (atom {}))
(def uploads
  "Upload registry: id -> descriptor map. Public for tests (recovery
  pins assert descriptors rehydrate after a restart); production
  writes flow through save-upload! only."
  (atom {}))
(defonce ^:private job-seq (atom 0))
(def ^:private max-jobs 60)
(def ^:private max-uploads 100)
(def ^:private max-upload-bytes (* 20 1024 1024))
(def ^:private max-events 200)

(def ^:private web-lanes
  "Per-session FIFO lanes over a bounded daemon pool: different sessions run
  in parallel (no head-of-line blocking on slow turns or approval waits), while
  turns in the same session stay strictly serialized."
  (session-lane/make-lanes {:max-workers 8 :name-prefix "theseus-web"}))

;; ---------- internals ----------

(defn- now-ms [] (System/currentTimeMillis))

(defn- persist-lane!
  "Write the registries through at the transitions that matter. Best
  effort: a persistence fault must never kill a turn."
  []
  (try (lane/persist! @jobs @uploads) (catch Exception _ nil)))

(defn- job-update!
  "Apply (f args…) to one job map, missing job = no-op. Varargs mirror
  clojure.core/update so call sites read like the update they are."
  [id f & args]
  (swap! jobs (fn [m]
                (if (contains? m id)
                  (apply update m id f args)
                  m))))

(defn- terminal!
  "One terminal transition with write-ahead persistence (ADR 0127): strip
   transient `:approval` and persist the terminal snapshot to web-lane.edn
   BEFORE publishing the terminal status into `@jobs` so no reader can observe
   `:done`/`:failed`/`:canceled` while any durable write is still in flight."
  [id & kvs]
  (let [apply-fn (fn [j] (dissoc (apply assoc j kvs) :approval))
        cur @jobs
        next-jobs (if (contains? cur id)
                    (update cur id apply-fn)
                    cur)]
    (try (lane/persist! next-jobs @uploads)
         (catch Exception e
           (binding [*out* *err*]
             (println "[web-turn] terminal persist failed:" (.getMessage e)))))
    (job-update! id apply-fn)))

(defn- bound-error [e]
  (let [m (or (.getMessage e) (str (class e)))]
    (if (> (count m) 400) (str (subs m 0 400) "…") m)))

(defn- bound-text
  "Any text bounded to display size; nil-safe."
  [s]
  (let [m (str (or s ""))]
    (if (> (count m) 200) (str (subs m 0 200) "…") m)))

(defn- append-event! [id entry]
  (job-update! id (fn [j]
                    (if (>= (count (:events j)) max-events) j
                      (update j :events conj entry)))))

(def ^:private max-partial-chars 65536)

(defn- append-partial! [id delta]
  (when (and (string? delta) (not (str/blank? delta)))
    (job-update! id (fn [j]
                      (let [cur (or (:partial j) "")]
                        (if (>= (count cur) max-partial-chars)
                          j
                          (assoc j :partial (str cur delta))))))))

(defn- web-emit
  "The :status/emit for web jobs: flow entries and live streaming text deltas
  land in the job map for SSE push, and completed tools journal breadcrumbs
  to pending-turns for crash recovery. Never throws."
  ([id] (web-emit id nil))
  ([id sid]
   (fn [{:keys [status tool args attempt kind reason delta]}]
     (try
       (case status
         :text/delta (append-partial! id delta)
         :tool/call (do (job-update! id dissoc :partial)
                        (append-event! id {:type "call" :tool (str tool)
                                           :context (flow/tool-context tool args)
                                           :at (now-ms)}))
         :tool/done (do (when sid
                          (try
                            (pending-turns/record-tool!
                             sid {:tool tool
                                  :context (flow/tool-context tool args)
                                  :ok? (boolean (:ok? args))})
                            (catch Exception _ nil)))
                        (append-event! id {:type "done" :tool (str tool)
                                           :ok (boolean (:ok? args)) :at (now-ms)}))
         :retry/attempt (append-event! id {:type "retry"
                                           :attempt (or attempt 1)
                                           :kind (some-> kind name)
                                           :reason (bound-text reason)
                                           :at (now-ms)})
         :turn/self-heal (append-event! id {:type "retry"
                                            :attempt (or attempt 1)
                                            :kind "self-heal"
                                            :reason (bound-text (or reason "stream-cutoff"))
                                            :at (now-ms)})
         :fallback/switch (append-event! id {:type "retry"
                                             :attempt 1
                                             :kind "fallback"
                                             :reason (bound-text (or reason "switching provider"))
                                             :at (now-ms)})
         :workflow/phase (append-event! id {:type "call"
                                            :tool "workflow"
                                            :context (bound-text (or reason "phase"))
                                            :at (now-ms)})
         nil)
       (catch Exception _ nil)))))

(defn- web-approver
  "The :approval/ask for web jobs: the shared waiting-approver with the
  notify surface pointed at the job. A decision POST (this module's
  decide!), a typed approval (approval-bypass!), or a plain
  approve/deny message resolves it through approvals.edn within the
  approver's 200ms poll."
  [id session-id cfg]
  (approval/waiting-approver
   {:session-id session-id
    :channel :web
    :timeout-ms (or (get-in cfg [:web :approval-timeout-ms]) 600000)
    :notify (fn [pending]
              (job-update! id assoc :approval
                           {:id (:approval/id pending)
                            :tool (str (:tool/name pending))
                            :context (flow/tool-context (:tool/name pending)
                                                        (:tool/args pending))})
              (persist-lane!)
              {:web/registered true})
    :on-expire (fn [_ _] (job-update! id dissoc :approval))}))

(def ^:private checkpoint-fields [:channel :job-id :started/at-ms :resume-count])

(defn- run-job!
  [id checkpoint]
  (when-let [job (get @jobs id)]
    (if (= :canceled (:status job))
      (persist-lane!) ; canceled before the lane worker picked it up
      (let [sid (:session/id job)
            replay? (:resumed-from-restart job)
            owned (volatile! nil)]
        (job-update! id assoc :status :running :started-at (now-ms))
        (persist-lane!)
        (try
          (let [entry (when (and replay? checkpoint)
                        (pending-turns/bump-resume! sid (assoc (select-keys checkpoint checkpoint-fields)
                                                              :channel :web :job-id id)))
                text (if replay? (some-> entry pending-turns/continuation-prompt)
                         (str/trim (str (or (:text job) ""))))
                atts (keep #(get @uploads %) (:attachment-ids job))
                drop-edited-turn! #(when (and (:edit job) (not replay?))
                                     (session/drop-last-turn! sid))]
            (when entry
              (vreset! owned entry)
              (append-event! id {:type "retry" :kind "auto-resume"
                                 :attempt (:resume-count entry)
                                 :reason "resumed after daemon restart" :at (now-ms)}))
            (cond
              (and replay? (nil? text))
              (terminal! id :status :interrupted :error "restart checkpoint no longer available"
                         :finished-at (now-ms))

              (and (str/blank? text) (empty? atts))
              (terminal! id :status :failed :error "empty message"
                         :finished-at (now-ms))

              (and (not replay?) (not= :a2a (:source job))
                   (approval/telegram-approval-reply text))
              (let [decision (approval/telegram-approval-reply text)
                    _ (drop-edited-turn!)
                    resolved (approval/resolve! sid decision)]
                (terminal! id :status :done
                           :final (approval/approval-reply-text resolved decision)
                           :finished-at (now-ms)))

              :else
              (let [cfg (config/load-config)
                    cmd (when-not (or replay? (= :a2a (:source job)))
                          (intake/chat-command text))
                    full-prompt (when-not cmd
                                  (if replay? text
                                    (str (or (intake/goal-command->plan-prompt text)
                                             (intake/skill-command text)
                                             text)
                                         (apply str (map #(intake/attachment-context
                                                           (:telegram cfg) %)
                                                         atts)))))
                    ;; A rejected skill (or unreadable attachment) must not erase history.
                    _ (drop-edited-turn!)
                    final (if cmd
                            (let [reply (intake/handle-chat-command cmd sid text nil nil)]
                              (when-not (= :new cmd)
                                (session/append-turn!
                                 sid {:session/id sid
                                      :user/input text
                                      :assistant/final (str reply)
                                      :source :command
                                      :created/at (str (java.time.Instant/now))}))
                              (str reply))
                            (let [images (pending-turns/surviving-images
                                          (if (and replay? (contains? entry :user/images))
                                            (:user/images entry)
                                            (filter #(str/starts-with? (or (:mime-type %) "") "image/") atts)))
                                  _ (when-not replay?
                                      (try
                                        (vreset! owned (pending-turns/record-start!
                                                        {:session/id sid :channel :web :job-id id
                                                         :prompt full-prompt :images images}))
                                        (catch Exception _ nil)))
                                  turn (core/run-turn!
                                        (assoc cfg
                                               :session/id sid
                                               :session/shared? false
                                               :graceful-max-rounds? true
                                               :web/job-id id
                                               :stream/enabled? true
                                               :status/emit (web-emit id sid)
                                               :turn/cancel? (fn [] (boolean (:cancel-requested (get @jobs id))))
                                               :user/images (not-empty images)
                                               :approval/ask (web-approver id sid cfg))
                                        full-prompt)]
                              (:assistant/final turn)))]
                (terminal! id :status (if (:cancel-requested (get @jobs id)) :canceled :done)
                           :final (str final)
                           :finished-at (now-ms)))))
          (catch Exception e
            (terminal! id :status :failed :error (bound-error e)
                       :finished-at (now-ms)))
          (finally
            (when-let [entry @owned]
              (try (pending-turns/complete! sid (select-keys entry checkpoint-fields))
                   (catch Exception e
                     (binding [*out* *err*]
                       (println "[web-turn] pending-turns complete failed:" (.getMessage e))))))))))))

(defn- prune-jobs! []
  (swap! jobs (fn [m]
                (let [excess (- (count m) max-jobs)]
                  (if (pos? excess)
                    (let [evict (->> (vals m)
                                     (remove #(contains? #{:queued :running} (:status %)))
                                     (sort-by :submitted-at)
                                     (take excess)
                                     (map :job/id))]
                      (if (seq evict) (apply dissoc m evict) m))
                    m)))))

(defn- prune-uploads! []
  (let [referenced (into #{} (mapcat :attachment-ids (vals @jobs)))
        [old new] (swap-vals!
                   uploads
                   (fn [m]
                     (let [excess (- (count m) max-uploads)]
                       (if (pos? excess)
                         (let [evict (->> m
                                          (remove (fn [[uid _]] (contains? referenced uid)))
                                          (sort-by (fn [[_ desc]] (:uploaded-at desc 0)))
                                          (take excess)
                                          (map first))]
                           (if (seq evict)
                             (apply dissoc m evict)
                             m))
                         m))))]
    (doseq [[uid desc] old
            :when (not (contains? new uid))]
      (try (fs/delete-if-exists (:path desc))
           (catch Exception _ nil)))))

;; ---------- public API (called by bb-agent.web routes) ----------

(defn- safe-upload-name
  "A sender-supplied name reduced to a harmless basename: no path
  grammar, no traversal, bounded length."
  [file-name]
  (let [base (-> (or file-name "upload.bin")
                 fs/file-name str
                 (str/replace #"[^A-Za-z0-9._ -]" "_"))]
    (if (str/blank? base)
      "upload.bin"
      (subs base 0 (min (count base) 80)))))

(defn- upload-kind
  "Honest kind derivation: image/* → vision input, audio/* (or the
  common voice extensions) → a voice note for STT, else a document."
  [mime-type path]
  (let [mime (some-> mime-type str str/lower-case)
        ext (some-> (fs/extension path) str str/lower-case)]
    (cond
      (str/starts-with? (or mime "") "image/") :photo
      (or (str/starts-with? (or mime "") "audio/")
          (contains? #{"ogg" "oga" "mp3" "m4a" "wav" "opus" "webm"} ext))
      :voice
      :else :document)))

(defn save-upload!
  "Persist one raw upload under channel_attachments/web and register its
  descriptor — the same {:kind :path :mime-type :bytes} shape the
  Telegram attachment module produces, so intake/attachment-context
  renders it verbatim. Images become vision input, audio becomes a
  voice note (STT through the same stt-bin), everything else a document."
  [file-name mime-type ^bytes bytes]
  (when (> (alength bytes) max-upload-bytes)
    (throw (ex-info (str "upload exceeds " max-upload-bytes " bytes")
                    {:web/upload? true :status 413})))
  (let [id (subs (str (java.util.UUID/randomUUID)) 0 12)
        safe-name (safe-upload-name file-name)
        dir (fs/path (config/home) "channel_attachments" "web")
        path (fs/path dir (str id "-" safe-name))
        desc {:kind (upload-kind mime-type path)
              :path (str path)
              :file-name safe-name
              :mime-type (some-> mime-type str)
              :bytes (alength bytes)
              :uploaded-at (now-ms)}]
    (fs/create-dirs dir)
    (fs/write-bytes path bytes)
    (swap! uploads assoc id desc)
    (prune-uploads!)
    (assoc desc :upload/id id)))

(defn submit-turn!
  "Queue one web turn: {:session id, :text s, :attachments [upload-id],
  :edit bool}. An :edit job drops the session's newest turn before the
  re-run (Telegram edit semantics: one replacement, no duplicate).
  Returns the queued job map. Throws on unknown attachment ids — the
  route turns that into a 400.

  Two identifier facts are kept apart, deliberately:

  `:session/id` is the session this turn belongs to, VERBATIM. It is the
  identity every consumer compares against, so it must survive unchanged —
  encoding happens only where a value becomes a path (session/session-file
  and friends already encode internally) plus the in-memory lane key here.

  `:context/id`, when the caller supplies one, is the protocol's own handle
  for the conversation (A2A's contextId) and is echoed back byte for byte.
  Deriving the echo from `:session/id` instead would rewrite the caller's
  value — the same defect as putting a filesystem-encoded id on the wire."
  [{:keys [session context-id text attachments edit source]}]
  (let [ids (mapv str (or attachments []))
        _ (when-let [missing (seq (remove #(contains? @uploads %) ids))]
            (throw (ex-info (str "unknown attachment ids: " (pr-str (vec missing)))
                            {:web/turn? true :status 400})))
        _ (when (and edit (str/blank? (str (or text ""))) (empty? ids))
            ;; an edit re-run must carry content: a blank edit would drop
            ;; the session's newest turn and then fail empty — history
            ;; loss, never acceptable at the queue seam.
            (throw (ex-info "edit requires text or attachments"
                            {:web/turn? true :status 400})))
        sid (or (not-empty (str session)) "web")
        cid (not-empty (str context-id))
        lane-key (session/safe-session-id sid)
        id (str "job-" (swap! job-seq inc))
        job (cond-> {:job/id id
                     :session/id sid
                     :status :queued
                     :text (str/trim (str (or text "")))
                     :attachment-ids ids
                     :edit (boolean edit)
                     :events []
                     :submitted-at (now-ms)}
              cid (assoc :context/id cid)
              source (assoc :source source))]
    (swap! jobs assoc id job)
    (persist-lane!)
    (session-lane/submit! web-lanes lane-key #(run-job! id nil))
    (prune-jobs!)
    job))

(defn job-view
  "The JSON-facing projection of one job: status, live flow events, a
  pending approval, the final reply, the error, registered artifacts.
  Bounded by construction.

  `:context/id` is echoed exactly as the caller supplied it. `:session/id`
  is the internal session name, verbatim (not a filesystem-encoded form), so
  a client that reads it back and resubmits addresses the same session."
  [id]
  (when-let [j (get @jobs (str id))]
    (-> (select-keys j [:job/id :session/id :context/id :status :events
                        :approval :final :error :cancel-requested
                        :submitted-at :started-at :finished-at])
        (assoc :artifacts (artifacts/artifacts-for id)))))

(defn recover-lane!
  "Boot (and test) recovery: hydrate the registries from disk and reconcile
  orphaned :web approvals left by a prior crash/restart.
  - Default (0-arg or {:auto-resume? false}): marks queued/running jobs
    :interrupted (conservative, never silently re-run).
  - {:auto-resume? true} (live daemon boot): auto-requeues never-started
    :queued jobs and auto-resumes checkpointed :running jobs with a
    continuation prompt (capped by pending-turns/max-resumes).
  Returns {:interrupted [ids] :reconciled-approvals [ids] :resumed [ids] ..}."
  ([] (recover-lane! {:auto-resume? false}))
  ([{:keys [auto-resume?]}]
   (let [report (lane/recover!)
         reconciled (try (approval/reconcile-channel! :web) (catch Exception _ []))
         _ (reset! jobs (:jobs report))
         _ (reset! uploads (:uploads report))
         _ (reset! job-seq (:next-seq report))
         resumed (if-not auto-resume?
                   []
                   (let [checkpoints (into {} (map (juxt :session/id identity))
                                           (pending-turns/recoverable :web))
                         running (set (:running-ids report))
                         entries (keep (fn [id]
                                         (let [job (get @jobs id)
                                               checkpoint (get checkpoints (:session/id job))
                                               replay? (or (contains? running id)
                                                           (:resumed-from-restart job)
                                                           (some? (:started-at job)))]
                                           (cond
                                             (not replay?) [id job nil]
                                             (= id (:job-id checkpoint)) [id job checkpoint])))
                                       (concat (:running-ids report) (:queued-ids report)))
                         ;; A fresh sibling must not replace the interrupted job's
                         ;; checkpoint before that job gets its original lane.
                         ordered (vec (sort-by (fn [[id job checkpoint]]
                                                 [(if checkpoint 0 1) (or (:submitted-at job) 0) id])
                                               entries))]
                     (doseq [[id _ checkpoint] ordered]
                       (job-update! id #(cond-> (-> % (assoc :status :queued)
                                                     (dissoc :error :finished-at))
                                          checkpoint (assoc :resumed-from-restart true))))
                     (when (seq (:interrupted report)) (persist-lane!))
                     (doseq [[id job checkpoint] ordered]
                       (session-lane/submit! web-lanes (session/safe-session-id (:session/id job))
                                             #(run-job! id checkpoint)))
                     (mapv first ordered)))]
     (assoc report :reconciled-approvals reconciled :resumed resumed))))

(defn cancel!
  "Cancel a web job. Queued: instant — the lane worker skips it. Running:
  an intent flag plus denial of any pending approval (that usually ends
  the wait); an in-flight provider call itself runs to completion — the
  honest limit, documented in the parity matrix. Idempotent on already
  terminal jobs (returns the state unchanged)."
  [id]
  (let [id (str id)
        job (get @jobs id)]
    (cond
      (nil? job) {:error "unknown-job"}
      (= :queued (:status job))
      (do (job-update! id assoc :status :canceled :finished-at (now-ms))
          (persist-lane!)
          {:canceled true :status :canceled})
      (= :running (:status job))
      (do (job-update! id assoc :cancel-requested true)
          (when-let [approval-id (get-in job [:approval :id])]
            (approval/resolve-by-id! approval-id (:session/id job) :deny)
            (job-update! id dissoc :approval))
          (persist-lane!)
          {:cancel-requested true :status :running})
      :else {:canceled false :status (:status job)})))

(defn retry!
  "Re-queue a failed/interrupted/canceled job's inputs as a NEW job.
  Old side effects already happened; retry is an explicit operator
  decision, same as re-sending the message."
  [id]
  (let [job (get @jobs (str id))]
    (cond
      (nil? job) {:error "unknown-job"}
      (not (contains? #{:failed :interrupted :canceled} (:status job)))
      {:error "not-retryable" :status (:status job)}
      :else (let [new-job (submit-turn! {:session (:session/id job)
                                         :text (:text job)
                                         :attachments (:attachment-ids job)})]
              {:retried true :job/id (:job/id new-job)}))))

(defn approval-bypass!
  "Typed approval replies resolve on the REQUEST thread, ahead of the
  single-lane queue — the exact Telegram ordering (process-message!
  checks approval replies before anything queues). A pending approval
  plus a blocked lane is the deadlock this kills: 'approve' typed into
  the composer answers the waiting turn instead of queuing behind it.
  Returns {:resolved true :reply s} or nil when the text is not an
  approval reply, or when no pending request of that session matched.

  The session id is taken VERBATIM: pending records store whatever the
  caller supplied, and approval/resolve! compares through
  session/same-session?, so encoding here would only make the identity
  ambiguous. The result is whatever resolve! actually returned — a nil
  there means nothing was answered, and this must not report success
  for it."
  [session text]
  (when-let [decision (approval/telegram-approval-reply (str text))]
    (let [sid (or (not-empty (str session)) "web")]
      (when-let [resolved (approval/resolve! sid decision)]
        {:resolved true
         :decision (name decision)
         :reply (approval/approval-reply-text resolved decision)}))))

(defn decide!
  "Resolve a pending approval by id — the web buttons. The decision
  lands in state/approvals.edn where the running turn's approver (any
  channel) picks it up within its 200ms poll."
  [approval-id decision]
  (if-not (contains? #{:approve :deny :approve-rest} decision)
    {:error "invalid-decision"}
    (let [job (some (fn [j] (when (= approval-id (get-in j [:approval :id])) j))
                    (vals @jobs))]
      (if-not job
        {:error "unknown-approval"}
        (let [resolved (approval/resolve-by-id! approval-id
                                                (:session/id job) decision)]
          (if resolved
            (do (job-update! (:job/id job) dissoc :approval)
                {:resolved true :decision decision})
            {:error "not-pending"}))))))

(defn reset-lane!
  "Tests: clear the registries. Never touches session files."
  []
  (reset! jobs {}) (reset! uploads {}))

(defn drain-and-shutdown!
  "Graceful SIGTERM drain for Web Deck: wait up to `grace-ms` for active
   session lanes to finish, flush web-lane.edn atomically, and optionally
   shut down the worker pool. Returns {:flushed? bool :remaining-lanes n}."
  ([] (drain-and-shutdown! {}))
  ([{:keys [grace-ms shutdown-pool?]
     :or {grace-ms 10000 shutdown-pool? true}}]
   (let [deadline (+ (System/currentTimeMillis) (long grace-ms))]
     (while (and (pos? (session-lane/active-count web-lanes))
                 (< (System/currentTimeMillis) deadline))
       (Thread/sleep 50))
     (let [remaining (session-lane/active-count web-lanes)
           flushed? (try
                      (lane/persist! @jobs @uploads)
                      true
                      (catch Exception _ false))]
       (when shutdown-pool?
         (session-lane/shutdown! web-lanes))
       {:flushed? flushed?
        :remaining-lanes remaining}))))
