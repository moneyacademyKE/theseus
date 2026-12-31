(ns bb-agent.telegram-flow
  "The turn's process rendered as ONE growing Telegram message — an HTML
   <blockquote expandable> edited in place — instead of one message per
   tool call (ADRs 0190, 0241, 0258).

   Pure HTML formatting, compression, preview windowing, HTML tag balancing,
   and tool-context extraction live in `bb-agent.telegram-flow-render`; this
   namespace owns per-turn flow state, adaptive 429-safe edit pacing,
   deleted-message self-recovery, Plan Card upserts, and `:status/emit`."
  (:require [bb-agent.plan :as plan]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-flow-render :as render]
            [bb-agent.telegram-presence :as presence]
            [clojure.string :as str]))

(defn tool-context
  "Delegate to `telegram-flow-render/tool-context` (preserved public API)."
  [tool-name args]
  (render/tool-context tool-name args))

(defn render-flow
  "Delegate to `telegram-flow-render/render-flow` (preserved public API)."
  [state]
  (render/render-flow state))

(defn make-flow
  "Per-turn flow state: entries in order, the flow message id once sent,
   and the turn's start time. Nothing is sent until the first entry.
   Pass {:async? true} in live daemons so Telegram HTTP stalls never block
   the turn thread."
  ([] (make-flow {:async? false}))
  ([{:keys [async? session-id reply-to-id] :or {async? false}}]
   (atom {:entries []
          :msg-id nil
          :session-id session-id
          :reply-to-id reply-to-id
          :reaction-tracker (delight/new-reaction-tracker)
          :orb-phase-tracker (atom nil)
          :stream-preview ""
          :last-stream-edit-ms 0
          :last-sent-html nil
          :last-plan-html nil
          :last-edit-ms 0
          :edit-count 0
          :workflow-inner-ops 0
          :started-ms (System/currentTimeMillis)
          :async? (boolean async?)
          :consecutive-errors 0
          :backoff-until 0
          :dirty? false
          :worker-running? false})))

(defn async-edit-interval-ms
  "Adaptive edit pacing for long turns: 400ms (0-10), 800ms (11-30),
   1500ms (31-45), 2500ms (46-60), and 4000ms (61+) to prevent Telegram
   429 flood waits and timeouts while keeping early responsiveness crisp."
  [edit-count]
  (let [n (long (or edit-count 0))]
    (cond
      (<= n 10) 400
      (<= n 30) 800
      (<= n 45) 1500
      (<= n 60) 2500
      :else 4000)))

(defn classify-telegram-error
  "Pure: classify a Telegram edit/send exception into :not-modified (benign
   no-op), :message-gone (deleted/invalid message id — re-send), :rate-limited
   (honor retry_after), or :transient (geometric backoff). Inspects both
   `(.getMessage e)` and `(:failure/description (ex-data e))` (ADR 0265)."
  [e next-error-count]
  (let [data (when (instance? clojure.lang.IExceptionInfo e) (ex-data e))
        msg (str (or (.getMessage ^Throwable e) "")
                 " "
                 (or (:failure/description data) ""))
        low (str/lower-case msg)
        status (or (:status data) (:failure/status data))
        retry-s (or (:retry-after data)
                    (:retry_after data)
                    (:failure/retry-after data)
                    (get-in data [:body :parameters :retry_after])
                    (when-let [[_ n] (re-find #"retry[_ ]after[\":=\s]+(\d+)" low)]
                      (parse-long n)))]
    (cond
      (str/includes? low "message is not modified")
      {:kind :not-modified :backoff-ms 0}

      (or (str/includes? low "message to edit not found")
          (str/includes? low "message_id_invalid"))
      {:kind :message-gone :backoff-ms 0}

      (or retry-s (= 429 status) (= :rate-limited (:failure/kind data)) (str/includes? low "too many requests"))
      {:kind :rate-limited :backoff-ms (* 1000 (max 1 (long (or retry-s 5))))}

      :else
      {:kind :transient :backoff-ms (* 5000 (min 6 (max 1 (long next-error-count))))})))

(defn- send-fresh-flow!
  [flow telegram-cfg chat-id thread-id html]
  (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                     {:thread-id thread-id
                                                      :parse-mode "HTML"})]
    (swap! flow (fn [s]
                  (cond-> (-> s
                              (assoc :last-sent-html html
                                     :last-edit-ms (System/currentTimeMillis)
                                     :consecutive-errors 0
                                     :backoff-until 0)
                              (update :edit-count (fnil inc 0)))
                    message-id (assoc :msg-id message-id))))
    (presence/typing! telegram-cfg chat-id {:thread-id thread-id})))

(defn- do-upsert!
  "Perform one Telegram flow send/edit with outbound HTML deduplication,
   deleted-card self-recovery, and classified failure backoff."
  [flow telegram-cfg chat-id thread-id]
  (let [now (System/currentTimeMillis)
        state @flow]
    (when (>= now (long (or (:backoff-until state) 0)))
      (let [html (render-flow state)
            mid (:msg-id state)]
        (when-not (or (str/blank? html) (and mid (= html (:last-sent-html state))))
          (try
            (if mid
              (do
                (delivery/edit-message-text! telegram-cfg chat-id mid html {:parse-mode "HTML" :timeout-ms 8000})
                (when-not (:settled state)
                  (presence/typing! telegram-cfg chat-id {:thread-id thread-id}))
                (swap! flow (fn [s]
                              (-> s
                                  (assoc :last-sent-html html
                                         :last-edit-ms (System/currentTimeMillis)
                                         :consecutive-errors 0
                                         :backoff-until 0)
                                  (update :edit-count (fnil inc 0))))))
              (when (or (seq (:entries state))
                        (not (str/blank? (str (:stream-preview state))))
                        (not (str/blank? (str (:reasoning-preview state)))))
                (send-fresh-flow! flow telegram-cfg chat-id thread-id html)))
            ;; Second form inside the try: a failed send/edit throws straight to
            ;; the catch, so a line here means the card actually carries it.
            ;; Derived from `state`, the same snapshot `render-flow` was given.
            (delight/note-orb-transition! (:orb-phase-tracker state) (:entries state))
            (catch Exception e
              (let [n (inc (long (or (:consecutive-errors @flow) 0)))
                    {:keys [kind backoff-ms]} (classify-telegram-error e n)]
                (case kind
                  :not-modified
                  (swap! flow assoc :last-sent-html html :consecutive-errors 0 :backoff-until 0)

                  :message-gone
                  (do
                    (swap! flow assoc :msg-id nil :last-sent-html nil)
                    (try
                      (send-fresh-flow! flow telegram-cfg chat-id thread-id html)
                      (catch Exception e2
                        (swap! flow assoc
                               :consecutive-errors n
                               :backoff-until (+ (System/currentTimeMillis) (* 5000 (min 6 n))))
                        (binding [*out* *err*]
                          (println (str "telegram flow recover send failed: " (.getMessage e2)))))))

                  (do
                    (swap! flow assoc
                           :consecutive-errors n
                           :backoff-until (+ (System/currentTimeMillis) backoff-ms))
                    (binding [*out* *err*]
                      (println (str "telegram flow upsert failed: " (.getMessage e)
                                    (when-let [d (:failure/description (ex-data e))]
                                      (str " (" d ")")))))))))))))))

(defn- upsert!
  "Send the flow message on first entry, edit it in place after. Never
   throws into the turn — a broken status surface must not kill work.
   When :async? is true, coalesces rapid updates on a single background worker
   with adaptive edit pacing so Telegram latency never stalls the turn."
  [flow telegram-cfg chat-id thread-id]
  (if (:async? @flow)
    (let [should-start? (volatile! false)]
      (swap! flow
             (fn [s]
               (if (:worker-running? s)
                 (do (vreset! should-start? false)
                     (assoc s :dirty? true))
                 (do (vreset! should-start? true)
                     (assoc s :dirty? true :worker-running? true)))))
      (when @should-start?
        (try
          (future
            (try
              (loop []
                (let [run? (volatile! false)]
                  (swap! flow
                         (fn [s]
                           (if (:dirty? s)
                             (do (vreset! run? true) (assoc s :dirty? false))
                             (do (vreset! run? false) (assoc s :worker-running? false)))))
                  (when @run?
                    (let [{:keys [msg-id last-edit-ms settled edit-count]} @flow
                          interval (async-edit-interval-ms edit-count)
                          wait-ms (when (and msg-id (not settled))
                                    (- interval
                                       (- (System/currentTimeMillis) (long (or last-edit-ms 0)))))]
                      (when (and wait-ms (pos? wait-ms))
                        (let [until (+ (System/currentTimeMillis) wait-ms)]
                          (loop []
                            (let [rem (- until (System/currentTimeMillis))]
                              (when (and (pos? rem) (not (:settled @flow)))
                                (Thread/sleep (min 20 rem))
                                (recur)))))))
                    (do-upsert! flow telegram-cfg chat-id thread-id)
                    (recur))))
              (catch Throwable _
                (swap! flow assoc :worker-running? false))))
          (catch Exception e
            (swap! flow assoc :worker-running? false)
            (when-not (str/includes? (.getName (class e)) "RejectedExecutionException")
              (binding [*out* *err*]
                (println (str "telegram flow worker start failed: " (.getMessage e)))))))))
    (do-upsert! flow telegram-cfg chat-id thread-id)))

(defonce ^:private session-plan-msg-ids (atom {}))

(defn clear-plan-card-cache!
  "Clear cached cross-turn Telegram Plan Card message IDs (used by tests)."
  []
  (reset! session-plan-msg-ids {}))

(defn- do-upsert-plan-card!
  [flow telegram-cfg chat-id thread-id p]
  (when-let [html (plan/render-plan-card-html p)]
    (let [now (System/currentTimeMillis)
          {:keys [plan-msg-id last-plan-html backoff-until]} @flow
          plan-key [chat-id thread-id (:title p)]
          effective-id (or plan-msg-id (get @session-plan-msg-ids plan-key))]
      (when (and (>= now (long (or backoff-until 0)))
                 (not (and effective-id (= html last-plan-html))))
        (try
          (if effective-id
            (try
              (delivery/edit-message-text! telegram-cfg chat-id effective-id html
                                           {:parse-mode "HTML" :timeout-ms 8000})
              (swap! flow assoc :plan-msg-id effective-id :last-plan-html html
                     :consecutive-errors 0 :backoff-until 0)
              (catch Exception e
                (case (:kind (classify-telegram-error e 1))
                  :not-modified
                  (swap! flow assoc :plan-msg-id effective-id :last-plan-html html)

                  :message-gone
                  (do
                    (swap! session-plan-msg-ids dissoc plan-key)
                    (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                                       {:thread-id thread-id
                                                                        :parse-mode "HTML"})]
                      (when message-id
                        (swap! session-plan-msg-ids assoc plan-key message-id)
                        (swap! flow assoc :plan-msg-id message-id :last-plan-html html))))

                  (throw e))))
            (let [{:keys [message-id]} (delivery/send-message! telegram-cfg chat-id html
                                                               {:thread-id thread-id
                                                                :parse-mode "HTML"})]
              (when message-id
                (swap! session-plan-msg-ids assoc plan-key message-id)
                (swap! flow assoc :plan-msg-id message-id :last-plan-html html
                       :consecutive-errors 0 :backoff-until 0))))
          (catch Exception e
            (let [n (inc (long (or (:consecutive-errors @flow) 0)))
                  {:keys [kind backoff-ms]} (classify-telegram-error e n)]
              (when-not (= :not-modified kind)
                (swap! flow assoc
                       :consecutive-errors n
                       :backoff-until (+ (System/currentTimeMillis) backoff-ms))
                (binding [*out* *err*]
                  (println (str "telegram plan card upsert failed: " (.getMessage e)
                                (when-let [d (:failure/description (ex-data e))]
                                  (str " (" d ")")))))))))))))

(defn- upsert-plan-card!
  [flow telegram-cfg chat-id thread-id p]
  (if (:async? @flow)
    (delight/run-parallel! #(do-upsert-plan-card! flow telegram-cfg chat-id thread-id p))
    (do-upsert-plan-card! flow telegram-cfg chat-id thread-id p)))

(defn- push-break-entry! [flow entry]
  (swap! flow (fn [s]
                (-> s
                    (update :entries conj entry)
                    (assoc :stream-round-break? true)))))

(defn flow-emit
  "The :status/emit handler for core/run-turn!: one entry per tool call
   with per-tool timing, effort/mode badge tracking, progress-guard events,
   and live in-place Telegram plan cards on `:plan/update`."
  [flow telegram-cfg chat-id thread-id]
  (fn [{:keys [status tool args attempt max-attempts reason plan archetype label
               delta effort tools-mode inner-calls]}]
    (case status
      :archetype/active
      (swap! flow assoc :archetype archetype :archetype-label label)

      :effort/active
      (swap! flow (fn [s]
                    (cond-> s
                      effort (assoc :effort effort)
                      tools-mode (assoc :tools-mode tools-mode))))

      :text/delta
      (when (and (string? delta) (pos? (count delta)))
        (let [now (System/currentTimeMillis)
              should-edit? (volatile! false)]
          (swap! flow (fn [s]
                        (let [prev (:stream-preview s)
                              s* (-> (render/append-stream-delta s delta)
                                     (assoc :reasoning-preview "" :workflow-narration nil))
                              next-p (:stream-preview s*)
                              elapsed (- now (long (or (:last-stream-edit-ms s) 0)))]
                          (if (and (>= elapsed 1200)
                                   (not= next-p prev)
                                   (not (str/blank? next-p)))
                            (do (vreset! should-edit? true)
                                (assoc s* :last-stream-edit-ms now))
                            s*))))
          (when @should-edit?
            (upsert! flow telegram-cfg chat-id thread-id))))

      :reasoning/delta
      (when (and (string? delta) (pos? (count delta)))
        (let [now (System/currentTimeMillis)
              should-edit? (volatile! false)]
          (swap! flow (fn [s]
                        (let [next-r (render/bound-preview-buffer (str (:reasoning-preview s) delta) 600)
                              elapsed (- now (long (or (:last-stream-edit-ms s) 0)))
                              s* (assoc s :reasoning-preview next-r)]
                          (if (and (str/blank? (str (:stream-preview s)))
                                   (>= elapsed 1500)
                                   (not (str/blank? next-r)))
                            (do (vreset! should-edit? true)
                                (assoc s* :last-stream-edit-ms now))
                            s*))))
          (when @should-edit?
            (upsert! flow telegram-cfg chat-id thread-id))))

      :plan/update
      (do (swap! flow assoc :plan plan)
          (upsert-plan-card! flow telegram-cfg chat-id thread-id plan)
          (when (:msg-id @flow)
            (upsert! flow telegram-cfg chat-id thread-id)))

      :codemode/auto-promoted
      (do (swap! flow assoc :tools-mode :codemode)
          (push-break-entry! flow {:name "codemode" :context "auto-switched to :codemode" :status :ok :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :infered/escalate
      (do (push-break-entry! flow {:name "escalate"
                                   :context (render/middle-truncate (str "auto-escalated (" (name (or reason :pressure)) ")")
                                                                    render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :progress/nudge
      (do (push-break-entry! flow {:name "pacing"
                                   :context (render/middle-truncate (str (or reason "finish-up pacing nudge"))
                                                                    render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :progress/halt
      (do (push-break-entry! flow {:name "progress-guard"
                                   :context (render/middle-truncate (str (or reason "wrapping up cleanly"))
                                                                    render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :tool/call
      (do (when (and (= "run_workflow" tool) (not (str/blank? (str (:description args)))))
            (swap! flow assoc :workflow-narration (:description args)))
          (push-break-entry! flow {:name tool
                                   :context (tool-context tool args)
                                   :status :running
                                   :started-ms (System/currentTimeMillis)})
          (when-let [rid (:reply-to-id @flow)]
            (when-let [em (delight/phase-emoji tool :running)]
              (delight/run-parallel! #(delight/react-phase! (:reaction-tracker @flow) telegram-cfg chat-id rid em))))
          (upsert! flow telegram-cfg chat-id thread-id))

      :turn/self-heal
      (do (push-break-entry! flow {:name "self-heal"
                                   :context (render/middle-truncate
                                             (str "attempt " (or attempt 1)
                                                  (when max-attempts (str "/" max-attempts))
                                                  " · " (or reason "stream-cutoff"))
                                             render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :fallback/switch
      (do (push-break-entry! flow {:name "fallback"
                                   :context (render/middle-truncate (str (or reason "switching provider"))
                                                                    render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :workflow/phase
      (do (when (number? inner-calls)
            (swap! flow update :workflow-inner-ops (fnil + 0) (long inner-calls)))
          (push-break-entry! flow {:name "workflow"
                                   :context (render/middle-truncate (str (or reason "phase"))
                                                                    render/context-cap)
                                   :status :ok
                                   :synthetic? true})
          (upsert! flow telegram-cfg chat-id thread-id))

      :tool/done
      (do (let [now (System/currentTimeMillis)]
            (swap! flow
                   (fn [s]
                     (let [idx (last (keep-indexed
                                      (fn [i e]
                                        (when (and (= tool (:name e))
                                                   (= :running (:status e)))
                                          i))
                                      (:entries s)))
                           ops (or (:inner-calls args) (:workflow/inner-calls args))
                           ops-n (cond (number? ops) (long ops)
                                       (coll? ops) (count ops)
                                       :else 0)]
                       (cond-> s
                         idx (update-in [:entries idx]
                                        (fn [e]
                                          (assoc e
                                                 :status (if (:ok? args) :ok :failed)
                                                 :duration-ms (or (:duration-ms args)
                                                                  (when-let [t0 (:started-ms e)]
                                                                    (max 0 (- now (long t0))))))))
                         (pos? ops-n) (update :workflow-inner-ops (fnil + 0) ops-n))))))
          (upsert! flow telegram-cfg chat-id thread-id))

      nil)))

(defn- do-settle! [flow telegram-cfg chat-id]
  (let [{:keys [msg-id backoff-until last-sent-html] :as state} @flow]
    (when (and msg-id (>= (System/currentTimeMillis) (or backoff-until 0)))
      (let [html (render-flow state)]
        (when-not (= html last-sent-html)
          (try
            (delivery/edit-message-text! telegram-cfg chat-id msg-id html {:parse-mode "HTML"})
            (swap! flow assoc :last-sent-html html)
            (catch Exception e
              (when-not (= :not-modified (:kind (classify-telegram-error e 1)))
                (binding [*out* *err*]
                  (println (str "telegram flow settle failed: " (.getMessage e)
                                " data=" (pr-str (ex-data e)))))))))))))

(defn settle!
  "Final flow edit: the footer becomes ✅ Finished / ❌ Failed with the
   turn's wall-clock duration and whimsical sign-off. No-op when the turn
   never called a tool."
  [flow telegram-cfg chat-id ok?]
  (swap! flow assoc :settled {:ok? ok?})
  (when-let [rid (:reply-to-id @flow)]
    (delight/run-parallel!
     #(delight/react-phase! (:reaction-tracker @flow) telegram-cfg chat-id rid
                            (delight/phase-emoji nil (if ok? :settled-ok :settled-fail)))))
  (if (:async? @flow)
    (when (or (:msg-id @flow) (seq (:entries @flow)))
      (upsert! flow telegram-cfg chat-id nil)
      (let [until (+ (System/currentTimeMillis) 200)]
        (loop []
          (when (and (:worker-running? @flow)
                     (< (System/currentTimeMillis) until))
            (Thread/sleep 10)
            (recur)))))
    (do-settle! flow telegram-cfg chat-id)))

(defn with-flow!
  "Run f (a thunk receiving the emit fn) inside a fresh flow: tool calls
   stream into ONE live topic message, settled ✅/❌ when f returns or
   throws."
  [telegram-cfg chat-id thread-id f]
  (let [flow (make-flow)
        reply (try
                (f (flow-emit flow telegram-cfg chat-id thread-id))
                (catch Exception e
                  (settle! flow telegram-cfg chat-id false)
                  (throw e)))]
    (settle! flow telegram-cfg chat-id true)
    reply))
