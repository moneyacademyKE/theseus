(ns bb-agent.telegram-lifecycle
  "Polling lifecycle: the Bot API GET transport, the getUpdates loop with
   its dedupe/offset ledger, the durable outbox drain, the SIGTERM hook,
   and boot ceremony. Extracted from telegram.clj (bk-bf8b, LOC ceiling);
   no behavior change. Update consumption lives in bb-agent.telegram-intake."
  (:require [bb-agent.recovered-failure :as recovered]
            [babashka.fs :as fs]
            [babashka.http-client :as http]
            [bb-agent.approval :as approval]
            [bb-agent.atomic-io :as aio]
            [bb-agent.autonomy-wiring :as aw]
            [bb-agent.beads :as beads]
            [bb-agent.blood-db :as blood-db]
            [bb-agent.blood-db-codegraph :as blood-db-codegraph]
            [bb-agent.bot-commands :as bot-commands]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.config :as config]
            [bb-agent.crash-flag :as crash-flag]
            [bb-agent.digest :as digest]
            [bb-agent.doctor :as doctor]
            [bb-agent.what-changed :as what-changed]
            [bb-agent.log-cap :as log-cap]
            [bb-agent.model-picker :as model-picker]
            [bb-agent.outbox :as outbox]
            [bb-agent.pending-turns :as pending-turns]
            [bb-agent.plan :as plan]
            [bb-agent.session :as session]
            [bb-agent.session-lane :as session-lane]
            [bb-agent.telegram-rich :as tr]
            [bb-agent.stop-intent :as stop-intent]
            [bb-agent.telegram-approval-ui :as approval-ui]
            [bb-agent.telegram-auto-register :as auto-reg]
            [bb-agent.telegram-delight :as delight]
            [bb-agent.telegram-delivery :as delivery]
            [bb-agent.telegram-group-context :as gctx]
            [bb-agent.telegram-group :as group]
            [bb-agent.telegram-intake :as intake]
            [bb-agent.telegram-media :as media]
            [bb-agent.telegram-polls :as polls]
            [bb-agent.telegram-social-video :as social-video]
            [bb-agent.telegram-state :as state]
            [bb-agent.version :as version]
            [cheshire.core :as json]
            [clojure.string :as str]))

(defn- api-url [{:keys [base-url token]} method]
  (str (str/replace (or base-url "https://api.telegram.org") #"/+$" "")
       "/bot" token "/" method))

(defn- api-get [cfg method opts]
  ;; Bounded calls on the resettable HTTP/1.1 Telegram client: an un-timed or
  ;; wedged HTTP/2/IPv6 connection hangs the poll-loop silently.
  (let [response (try
                   (http/get (api-url cfg method)
                             (assoc opts :throw false
                                    :client (delivery/telegram-http-client)
                                    :timeout (or (:timeout-ms cfg) 15000)))
                   (catch Exception e
                     (when (or (instance? java.net.http.HttpTimeoutException e)
                               (instance? java.io.IOException e))
                       (delivery/reset-telegram-http-client!))
                     (throw e)))]
    (or (try (json/parse-string (:body response) keyword)
             (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/api-get e)))
        {:ok false
         :error_code (:status response)
         :description (str "non-JSON response (HTTP " (:status response) ")")})))

(defn- api-get! [cfg method opts]
  ;; api-get that THROWS on non-ok bodies — for callers that must not
  ;; mistake an API failure for "no updates".
  (let [body (api-get cfg method opts)]
    (if (and (map? body) (true? (:ok body)))
      body
      (throw (ex-info (str "telegram api error: " (:error_code body)
                           " " (:description body))
                      {:method method :body body})))))

(defonce ^:private last-poll-error (atom nil))

(defn- report-poll-error!
  "Print an API failure once per distinct error (and a recovery line when it
  clears). Failures here previously vanished into an empty updates list —
  the bot sat deaf with a healthy-looking process for 18h (2026-09-05/06)."
  [body]
  (let [desc (str "status " (:error_code body) ": " (:description body))]
    (when (not= desc @last-poll-error)
      (reset! last-poll-error desc)
      (println (str "telegram api error: " desc))
      (flush))))

(defn- clear-poll-error! []
  (when (some? @last-poll-error)
    (reset! last-poll-error nil)
    (println "telegram api recovered")
    (flush)))

(defn- get-bot [cfg]
  (:result (api-get! cfg "getMe" {:headers {"accept" "application/json"}})))

(defn- get-chat-member [cfg chat-id user-id]
  (let [body (api-get cfg "getChatMember"
                      {:headers {"accept" "application/json"}
                       :query-params {:chat_id chat-id :user_id user-id}})]
    (when (and (map? body) (true? (:ok body)))
      (:result body))))

(defn- get-updates [cfg]
  (let [body (api-get cfg "getUpdates"
                      (cond-> {:headers {"accept" "application/json"}}
                        (state/load-offset) (assoc :query-params {:offset (state/load-offset)})
                        (:reactions-context cfg true)
                        (assoc-in [:query-params :allowed_updates]
                                  (json/generate-string
                                   ["message" "edited_message" "channel_post"
                                    "edited_channel_post" "callback_query"
                                    "message_reaction" "my_chat_member"
                                    "poll_answer"]))))]
    (if (and (map? body) (true? (:ok body)))
      (do (clear-poll-error!)
          {:updates (or (:result body) []) :conflict? false})
      (do (report-poll-error! body)
          {:updates []
           :conflict? (str/includes? (str/lower-case (str (:description body)))
                                     "conflict")}))))

(def ^:private telegram-lanes
  "Per-(chat, topic) FIFO lanes over a bounded daemon pool so slow turns or
   approval waits in one chat/topic never block other chats/topics or callbacks."
  (session-lane/make-lanes {:max-workers 8 :name-prefix "theseus-tg"}))

(def ^:private in-flight-updates
  "Update IDs currently executing on async telegram-lanes so the next getUpdates
   cycle does not redeliver them before mark-done! commits their offset."
  (atom #{}))

(def ^:private ledger-lock (Object.))

(defn- mark-done!
  "Per-unit durability ledger, written AFTER the unit dispatches (audit H1).
   Serialized under ledger-lock with monotonic offset advance so parallel
   chat/topic lanes finishing out of order never roll back getUpdates offset."
  [seen processed updates]
  (when (seq updates)
    (locking ledger-lock
      (let [last-id (apply max (map :update_id updates))
            prev-offset (or (state/load-offset) 0)
            next-offset (max prev-offset (inc last-id))]
        (doseq [u updates]
          (swap! seen conj (:update_id u))
          (swap! processed inc))
        (state/save-seen! (into (state/load-seen) @seen))
        (state/save-offset! next-offset)))))

(defn- lane-rejected?
  "True when submit! delivered a pool rejection instead of running the unit
   (SIGTERM window). The promise is the rejection channel: a promise realized
   with a RejectedExecutionException proves nothing ran, so the update must be
   DEFERRED for redelivery rather than acknowledged."
  [p]
  (and (realized? p)
       (session-lane/rejection? (deref p))))

(defn- defer-batch!
  "Un-pin update ids that never reached a worker. Leaving the offset
   un-advanced and the ids out of the seen ledger is what makes Telegram
   redeliver them at next boot; at 06:47:56Z the shutdown acked them anyway
   and two operator messages were answered by silence."
  [ids]
  (apply swap! in-flight-updates disj ids)
  (binding [*out* *err*]
    (println (str "telegram lane pool gone; deferring " (pr-str (vec ids))
                  " for redelivery"))
    (flush)))

(defn- drain-outbox!
  "Re-attempt every persisted-but-unconfirmed outbound message through the
   same result-aware delivery ladder as a live send, with exponential backoff
   so brief network/Telegram blips never burn all attempts in 10 seconds."
  [telegram-cfg]
  (let [outbox-cfg (assoc telegram-cfg
                          :outbox-backoff-ms
                          (or (:outbox-backoff-ms telegram-cfg)
                              outbox/default-backoff-ms))]
    (outbox/drain!
     outbox-cfg
     (fn [record]
       (delivery/post-api telegram-cfg (:method record)
                          {:headers {"content-type" "application/json"}
                           :body (json/generate-string (:params record))}
                          (:routing record)
                          delivery/default-runtime)))))

(defn poll-once!
  ([] (poll-once! {}))
  ([{:keys [async? announce?]}]
   (let [cfg (config/load-config)
         telegram-cfg (:telegram cfg)
         _ (let [problems (config/validate-telegram telegram-cfg)]
             (when (seq problems)
               (throw (ex-info "Telegram config invalid" {:errors problems}))))
         live-cfg (atom (assoc cfg :telegram telegram-cfg))
         bot (get-bot telegram-cfg)
         {:keys [updates conflict?]} (get-updates telegram-cfg)
         seen (atom (state/load-seen))
         processed (atom 0)
         pending (atom [])]
     ;; Ledger writes happen per-unit AFTER dispatch (audit H1) — never as a
     ;; pre-pass. Advancing the offset before the turns run meant a crash
     ;; mid-dispatch silently lost every unprocessed update.
     (let [in-flight @in-flight-updates
           fresh (remove #(or (contains? @seen (:update_id %))
                              (contains? in-flight (:update_id %)))
                         updates)
           [_ social-updates] (social-video/partition-updates! cfg fresh)
           social-ids (into #{} (map :update_id) social-updates)
           kind (fn [u] (if (contains? social-ids (:update_id u))
                          :social-video (media/update-kind u)))]
       ;; Social-video requests are already durable; publisher echoes have no job.
       ;; Neither enters the model lane. Kick even on an empty poll to recover queued work.
       (social-video/kick! cfg)
       ;; Dispatch in update order: reactions and edits land as notes for the
       ;; NEXT turn, not one that already ran. Consecutive message runs still
       ;; batch as albums. Message batches run on per-(chat, topic) FIFO lanes
       ;; so distinct chats/topics run in parallel without head-of-line blocking.
       (doseq [chunk (partition-by kind fresh)]
         (if (= :message (kind (first chunk)))
           (doseq [batch (media/batches chunk)]
             ;; Record every observed group message so future turns have
             ;; conversational context — independent of whether we respond.
             (when (:group-context telegram-cfg true)
               (doseq [u (:updates batch)]
                 (let [m (media/message u)
                       cid (get-in m [:chat :id])]
                   (when (and cid (neg? (long cid)))
                     (gctx/record! cid {:message-id (:message_id m)
                                        :from (or (get-in m [:from :first_name])
                                                  (get-in m [:from :username]))
                                        :text (or (:text m) (:caption m))}
                                   :size (or (:group-context-size telegram-cfg) 30)
                                   :thread-id (group/topic-id m))))))
             (let [first-msg (media/message (first (:updates batch)))
                   reg-res (auto-reg/maybe-register-on-message-detail!
                            @live-cfg bot first-msg
                            #(get-chat-member telegram-cfg %1 %2))
                   cfg* (:cfg reg-res)
                   lane-key [(get-in first-msg [:chat :id]) (group/topic-id first-msg)]
                   batch-ids (mapv :update_id (:updates batch))
                   first-text (group/normalize-command
                               (or (:text first-msg) (:caption first-msg)) bot)
                   lane-bypass? (and (not (:album? batch))
                                     (or (some? (approval/telegram-approval-reply first-text))
                                         (stop-intent/stop-intent? first-text)))]
               (reset! live-cfg cfg*)
               (when (:registered? reg-res)
                 (println (str "telegram: auto-registered admin chat " (:chat-id reg-res)))
                 (flush)
                 (try
                   (delivery/send-message! telegram-cfg (:chat-id reg-res)
                                           (auto-reg/welcome-message reg-res))
                   (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/poll-once! e))))
               (if lane-bypass?
                 ;; Typed approval replies and /stop signals resolve AHEAD of
                 ;; the per-session lane (exact parity with web_turn) so
                 ;; typing 'approve' or '/stop' never deadlocks behind an
                 ;; active turn.
                 (do (intake/process-message! cfg* bot first-msg)
                     (mark-done! seen processed (:updates batch)))
                 (do (swap! in-flight-updates into batch-ids)
                     (let [p (session-lane/submit!
                              telegram-lanes
                              lane-key
                              (fn []
                                (try
                                  (if (:album? batch)
                                    (intake/process-album!
                                     cfg* bot
                                     (update batch :messages
                                             (fn [ms] (mapv #(assoc % :theseus/update-ids batch-ids) ms))))
                                    (intake/process-message!
                                     cfg* bot (assoc first-msg :theseus/update-ids batch-ids)))
                                  (mark-done! seen processed (:updates batch))
                                  (catch Throwable t
                                    (binding [*out* *err*]
                                      (println (str "telegram lane error (batch " (pr-str batch-ids) "): "
                                                    (or (.getMessage t) (str (class t))))))
                                    (when-not async? (throw t)))
                                  (finally
                                    (swap! in-flight-updates #(apply disj % batch-ids))))))]
                       ;; A promise delivered with a pool rejection means the unit
                       ;; NEVER ran: defer for redelivery instead of parking it
                       ;; in @pending, where the sync drain below re-throws it
                       ;; after mark-done! already decided the update was acked.
                       (if (lane-rejected? p)
                         (defer-batch! batch-ids)
                         (swap! pending conj p)))))))
           (doseq [u chunk]
             (if (= :edited (media/update-kind u))
               (let [edited (media/edited-message u)
                     lane-key [(get-in edited [:chat :id]) (group/topic-id edited)]
                     uid (:update_id u)
                     cfg* @live-cfg]
                 (swap! in-flight-updates conj uid)
                 (let [p (session-lane/submit!
                          telegram-lanes
                          lane-key
                          (fn []
                            (try
                              (intake/handle-edited! cfg* bot edited)
                              (mark-done! seen processed [u])
                              (catch Throwable t
                                (binding [*out* *err*]
                                  (println (str "telegram edited-lane error (uid " uid "): "
                                                (or (.getMessage t) (str (class t))))))
                                (when-not async? (throw t)))
                              (finally
                                (swap! in-flight-updates disj uid)))))]
                   (if (lane-rejected? p)
                     (defer-batch! [uid])
                     (swap! pending conj p))))
               (do
                 (case (kind u)
                   :social-video nil
                   :reaction (intake/handle-reaction! @live-cfg (:message_reaction u))
                   :my_chat_member
                   (let [res (auto-reg/handle-my-chat-member! @live-cfg (:my_chat_member u))]
                     (when (:registered? res)
                       (reset! live-cfg (:cfg res))
                       (println (str "telegram: auto-registered admin chat " (:chat-id res)))
                       (flush)
                       (try
                         (delivery/send-message! telegram-cfg (:chat-id res)
                                                 (auto-reg/welcome-message res))
                         (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/poll-once! e)))))
                   (cond
                     (:poll_answer u)
                     (polls/handle-poll-answer! @live-cfg (:poll_answer u))

                     (:callback_query u)
                     (or (intake/handle-delight-callback! @live-cfg bot u)
                         (model-picker/handle-callback! @live-cfg u)
                         (approval-ui/handle-callback! @live-cfg u))))
                 (mark-done! seen processed [u])))))))
     (when-not async?
       (doseq [p @pending]
         (let [res @p]
           (when (instance? Throwable res)
             (throw res)))))
     (try (drain-outbox! telegram-cfg)
          (catch Exception e
            (binding [*out* *err*] (println (str "[telegram] drain-outbox error: " (.getMessage e))))))
     (try (digest/maybe-digest!
           telegram-cfg
           {:today (str (java.time.LocalDate/now))
            :hour (.getHour (java.time.LocalTime/now))})
          (catch Exception e
            (binding [*out* *err*] (println (str "[telegram] maybe-digest error: " (.getMessage e))))))
     (try (when-let [primary-chat (first (:allowed-chat-ids telegram-cfg))]
            (delight/maybe-curiosity-ping! telegram-cfg primary-chat (beads/repo-root)))
          (catch Exception e
            (binding [*out* *err*] (println (str "[telegram] curiosity-ping error: " (.getMessage e))))))
     (when announce?
       (try (what-changed/maybe-announce!
             telegram-cfg
             (fn [chat-id text]
               (delivery/send-html! telegram-cfg chat-id (tr/to-html (str (or text ""))) {})))
            (catch Exception e
              (binding [*out* *err*] (println (str "[telegram] maybe-announce error: " (.getMessage e)))))))
     {:updates @processed :conflict? conflict?})))

(declare release-instance-lock!)

(defn- install-shutdown-hook!
  "SIGTERM (launchd kickstart, system stop) used to amputate the poller
   mid-cycle: in-flight sends died and the getUpdates request stayed held,
   so the replacement process ate a 409 Conflict and one delivery was lost
   (2026-09-08). The hook flips :running? off, then gives an in-flight cycle
   up to `grace-ms` to finish before the VM halts. A sleeping poller exits
   immediately; a working one gets bounded grace and no more.

   No final drain here: the outbox drains every cycle during life and again
   on the next boot, so a hook-side drain would duplicate responsibility for
   zero additional guarantee."
  [lifecycle grace-ms]
  (.addShutdownHook
   (Runtime/getRuntime)
   (Thread.
    (fn []
      (swap! lifecycle assoc :running? false)
      (let [deadline (+ (System/currentTimeMillis) grace-ms)]
        (while (and (or (:in-cycle? @lifecycle)
                        (seq @in-flight-updates))
                    (< (System/currentTimeMillis) deadline))
          (Thread/sleep 50)))
      (when (or (:in-cycle? @lifecycle) (seq @in-flight-updates))
        (try (crash-flag/write-crash-flag! {:reason "sigterm-in-cycle"
                                            :task "telegram-poll"})
             (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/install-shutdown-hook! e))))
      (session-lane/shutdown! telegram-lanes)
      (release-instance-lock!)
      (println (str "poller: graceful shutdown (in-flight-cycle="
                    (boolean (:in-cycle? @lifecycle))
                    ", in-flight-lanes=" (count @in-flight-updates) ") @ "
                    (java.time.Instant/now)))
      (flush))))
  lifecycle)

(defn- instance-lock-path []
  (str (fs/path (config/home) "state" "poller.pid")))

(defn- instance-mutex-path []
  (str (fs/path (config/home) "state" ".poller.pid.lock")))

(defn release-instance-lock!
  "Remove state/poller.pid if it still names this process's PID."
  []
  (let [path (instance-lock-path)
        my-pid (.pid (java.lang.ProcessHandle/current))]
    (try
      (aio/with-file-lock (instance-mutex-path)
        (fn []
          (when (fs/regular-file? path)
            (let [pid (parse-long (str/trim (slurp path)))]
              (when (= pid my-pid)
                (fs/delete-if-exists path))))))
      (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/release-instance-lock! e)))))

(defn acquire-instance-lock!
  "The poller is a singleton: two live pollers fight over getUpdates and
   both lose — 409 wars, orphaned deliveries, the v1.0.0-cut orphan race.
   bk-8ba2: the lock is a PID file (state/poller.pid), serialized via a
   companion lock file so concurrent startups never race. A live foreign PID
   refuses the boot; a stale file (dead PID) is taken over. Returns true
   when this process holds the lock after the call."
  []
  (let [path (instance-lock-path)
        my-pid (.pid (java.lang.ProcessHandle/current))]
    (aio/with-file-lock (instance-mutex-path)
      (fn []
        (if (and (fs/exists? path)
                 (let [pid (try (parse-long (str/trim (slurp path)))
                                (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/acquire-instance-lock! e)))]
                   (and pid (not= pid my-pid)
                        (boolean (some-> (java.lang.ProcessHandle/of (long pid))
                                         (.orElse nil)
                                         (.isAlive))))))
          false
          (do (aio/write-private-file! path (str my-pid))
              true))))))

(defn run-poll-cycles!
  "The poll-loop skeleton with its body injected, so the lifecycle is
   testable without the Bot API. Runs `body-fn` until :running? flips false
   (the shutdown hook does that on SIGTERM); :in-cycle? is true exactly
   while a body run is in flight so the hook waits for the current cycle
   instead of cutting it.

   Failure posture (bk-9394): a throwing body backs off geometrically —
   interval × 1, 2, 4, 8, capped at 16× — so an outage doesn't hot-loop
   against a dead network (one 2026-09-10 outage produced 2,400+ identical
   error lines). Logging is throttled: the 1st failure, every 30th, and one
   recovery line when a cycle succeeds again. A getUpdates conflict keeps
   its fixed 5× backoff. Returns the completed cycle count."
  [lifecycle interval-ms body-fn]
  (loop [cycles 0 failures 0]
    (if-not (:running? @lifecycle)
      cycles
      (let [result (try
                     (swap! lifecycle assoc :in-cycle? true)
                     (body-fn)
                     (catch Exception e
                       (let [n (inc failures)]
                         (when (or (= n 1) (zero? (mod n 30)))
                           (println (session/redact-secrets
                                     (str "telegram poll error #" n " ["
                                          (.getName (.getClass e)) "] "
                                          (.getMessage e)
                                          (when-let [d (ex-data e)]
                                            (str " data " (pr-str d)))
                                          " @ " (java.time.Instant/now))))
                           (flush)))
                       ::failed))]
        (swap! lifecycle assoc :in-cycle? false)
        (cond
          (= ::failed result)
          (do (Thread/sleep (long (* interval-ms
                                     (bit-shift-left 1 (min failures 4)))))
              (recur (inc cycles) (inc failures)))

          (:conflict? result)
          (do (when (pos? failures)
                (println (str "telegram poll recovered after " failures
                              " consecutive error(s) @ " (java.time.Instant/now)))
                (flush))
            (Thread/sleep (long (* 5 interval-ms)))
            (recur (inc cycles) 0))

          :else
          (do (when (pos? failures)
                (println (str "telegram poll recovered after " failures
                              " consecutive error(s) @ " (java.time.Instant/now)))
                (flush))
            (Thread/sleep (long interval-ms))
            (recur (inc cycles) 0)))))))

(defn telegram-session-lane
  "Parse a Telegram session id (`telegram-<chat-id>`,
   `telegram-<chat-id>-topic-<thread-id>`, or `telegram-<chat-id>-<thread-id>`,
   supporting negative supergroup IDs) into `[chat-id thread-id]`, or nil for
   non-Telegram sessions."
  [session-id]
  (when (and (string? session-id) (str/starts-with? session-id "telegram-"))
    (let [rest-str (subs session-id (count "telegram-"))]
      (when-let [[_ chat-str thread-str] (re-matches #"^(-?\d+)(?:-(?:topic-)?(\d+))?$" rest-str)]
        [(parse-long chat-str) (when thread-str (parse-long thread-str))]))))

(def default-boot-plan-resume-max-age-ms (* 10 60 1000))

(defn- plan-last-activity-ms [p]
  (let [step-ts (mapcat (fn [s] [(:started-at s) (:completed-at s) (:skipped-at s)]) (:steps p))
        all-ts (filter number? (cons (:created-at p) step-ts))]
    (when (seq all-ts) (apply max all-ts))))

(defn collect-resumable-plan-turns
  "Find active resumable Plan Engine v2 plans for Telegram sessions not already
   being resumed by pending-turns, age-gated to plans active within
   `max-age-ms` (default 10 min) so daemon restarts never resurrect stale old
   plans into zombie background spins."
  ([already-resuming-sids]
   (collect-resumable-plan-turns already-resuming-sids {}))
  ([already-resuming-sids {:keys [now-ms max-age-ms]
                           :or {now-ms (System/currentTimeMillis)
                                max-age-ms default-boot-plan-resume-max-age-ms}}]
   (let [skip (set (or already-resuming-sids #{}))]
     (->> (plan/resumable-plans)
          (keep (fn [p]
                  (let [sid (or (:session/id p) (:session-id p))
                        last-ms (plan-last-activity-ms p)
                        fresh? (or (nil? max-age-ms)
                                   (and last-ms (<= (- (long now-ms) (long last-ms)) (long max-age-ms))))]
                    (when (and sid fresh? (not (contains? skip sid)))
                      (when-let [[chat-id thread-id] (telegram-session-lane sid)]
                        (when-let [updated (plan/record-resume! sid)]
                          (when-let [prompt (plan/resume-prompt updated)]
                            {:session/id sid
                             :chat-id chat-id
                             :thread-id thread-id
                             :title (:title p)
                             :prompt prompt})))))))
          vec))))

(defn poll-loop!
  "Continuous polling with a sleep between cycles. Stop with ctrl-c.
   A getUpdates conflict (another active client) backs off 5x for one
   cycle instead of hammering the API. Registers the Telegram command
   menu at boot — failure prints one line and never blocks polling."
  [& {:keys [interval-ms] :or {interval-ms 2000}}]
  ;; bk-8ba2: singleton gate BEFORE any boot side effects — a second poller
  ;; must fail fast, not discover the 409 war after registering commands.
  (when-not (acquire-instance-lock!)
    (binding [*out* *err*]
      (println (str "telegram: another live poller holds "
                    (instance-lock-path) " — refusing to start")))
    (flush)
    (System/exit 1))
  (let [boot-cfg (config/load-config)]
    ;; bk-e6ff: cap the launchd log BEFORE boot output lands — in-place
    ;; truncation, never a rename (the fd stays on the inode).
    (log-cap/cap-log!
     (str (fs/path (config/home) "state" "telegram-poll.log"))
     (get-in boot-cfg [:telegram :log-max-bytes] log-cap/default-max-bytes)
     (get-in boot-cfg [:telegram :log-keep-bytes] log-cap/default-keep-bytes))
    ;; bk-173e: the boot log answers "what version is running" — no ps, no prayer.
    (println (str "theseus " version/v " booting"))
    (when-let [{:keys [notice]} (try (crash-flag/consume-crash-flag!) (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/read-boot-crash-flag e)))]
      (println (str "boot crash recovery: " notice)))
    (when-let [reconciled (seq (try (approval/reconcile-channel! :telegram) (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/reconcile-boot-approvals e))))]
      (println (str "boot approval recovery: pruned " (count reconciled) " orphaned :telegram approval(s)")))
    (aw/boot-self-heal!)
    (bot-commands/register-safely!)
    ;; Async CodeGraph warm so the first (verify-changed!) hits a warm index,
    ;; then sync the warm graph into BloodDB when theseus.bdb is present.
    (when-let [cwd (or (:cwd boot-cfg) (System/getProperty "user.dir"))]
      (when (fs/directory? (fs/path cwd "src"))
        (future
          (when-let [g (try (code-graph/index cwd)
                            (catch Exception e
                              (recovered/report! :bb-agent.telegram-lifecycle/warm-code-graph e)
                              nil))]
            (when (and (blood-db/available?) (blood-db/db-exists?))
              (try
                (blood-db-codegraph/sync-graph! cwd (blood-db/default-db-path) {:graph g})
                (catch Exception e
                  (recovered/report! :bb-agent.telegram-lifecycle/sync-blood-db-code-graph e))))))))
    ;; bk-1825: doctor-lite at boot. Print every check; on errors, shout —
    ;; log line + owner DM via the durable outbox. Never throws: a health
    ;; check bug must not block polling.
    (try
      (let [checks (doctor/run-checks)]
        (doseq [c checks]
          (println (str "boot health " (doctor/format-check c))))
        (when-let [summary (doctor/degraded-summary checks)]
          (println summary)
          (flush)
          (when-let [chat-id (get-in boot-cfg [:notify :chat-id])]
            (try (delivery/send-or-enqueue! (:telegram boot-cfg) chat-id summary)
                 (catch Exception e
                   (println (str "boot degraded announce failed: " (.getMessage e))))))))
      (catch Exception e
        (println (str "boot health check failed (non-fatal): " (.getMessage e)))))
    (flush))
  ;; Legacy Goal Runner boot recovery retired (ADR 0138).
  ;; Plan Engine v2 post-restart auto-resume runs below right after pending-turns
  ;; so active plans are deduplicated against interrupted turns.
  (aw/recover-orchestrators-async! nil)
  ;; Durable pending-turn auto-resume + Plan Engine v2 boot recovery:
  ;; any Telegram turn or active plan interrupted by a process crash/restart
  ;; resumes asynchronously on its (chat, topic) lane.
  (let [resumed-sids (atom #{})]
    (try
      (when-let [interrupted (seq (filter intake/replay-message (pending-turns/recoverable :telegram)))]
        (let [cfg (config/load-config)
              bot (try (get-bot (:telegram cfg)) (catch Exception e (recovered/report! :bb-agent.telegram-lifecycle/get-bot-for-replay e)))
              resumed-uids (vec (mapcat :update-ids interrupted))]
          (swap! resumed-sids into (map :session/id interrupted))
          ;; Deduplicate against getUpdates: mark the interrupted updates as seen
          ;; and in-flight BEFORE polling starts so the raw message isn't queued
          ;; a second time behind resume-pending-turn!.
          (when (seq resumed-uids)
            (locking ledger-lock
              (state/save-seen! (into (state/load-seen) resumed-uids)))
            (swap! in-flight-updates into resumed-uids))
          (println (str "boot turn auto-resume: queuing " (count interrupted) " interrupted Telegram turn(s)"))
          (doseq [entry interrupted]
            (let [lane-key [(:chat-id entry) (:thread-id entry)]
                  uids (vec (:update-ids entry))]
              (session-lane/submit!
               telegram-lanes
               lane-key
               (fn []
                 (try
                   (intake/resume-pending-turn! cfg bot entry)
                   (finally
                     (when (seq uids)
                       (swap! in-flight-updates #(apply disj % uids)))))))))))
      (catch Exception e
        (println (str "turn auto-resume at boot failed (non-fatal): " (.getMessage e)))))
    (try
      (when-let [plan-turns (seq (collect-resumable-plan-turns @resumed-sids))]
        (let [cfg (config/load-config)
              bot (try (get-bot (:telegram cfg))
                       (catch Exception e
                         (println (str "plan auto-resume get-bot failed (non-fatal): " (.getMessage e)))
                         nil))]
          (println (str "boot plan auto-resume: queuing " (count plan-turns) " unfinished plan(s)"))
          (doseq [{:keys [chat-id thread-id] :as item} plan-turns]
            (let [entry (pending-turns/record-start! (assoc item :channel :telegram))]
              (session-lane/submit!
               telegram-lanes
               [chat-id thread-id]
               (fn []
                 (intake/resume-pending-turn! cfg bot entry)))))))
      (catch Exception e
        (println (str "plan auto-resume at boot failed (non-fatal): " (.getMessage e))))))
  (flush)
  (let [lifecycle (install-shutdown-hook!
                   (atom {:running? true :in-cycle? false}) 10000)]
    (run-poll-cycles! lifecycle interval-ms
                      (fn [] (poll-once! {:async? true :announce? true})))))
