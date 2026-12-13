(ns bb-agent.schedule
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.aci :as aci]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.core :as core]
            [bb-agent.cron :as cron]
            [bb-agent.outbox :as outbox]
            [bb-agent.platform :as platform]
            [bb-agent.queue-brake :as queue-brake]
            [bb-agent.schedule-probe :as schedule-probe]
            [clojure.string :as str]))

(def ^:private schedule-brake (queue-brake/create-brake {:max-depth 2}))

(defn schedules-file []
  (fs/path (config/home) "state" "schedules.edn"))

(defn runs-file []
  (fs/path (config/home) "state" "schedule-runs.edn"))

(defn load-schedules []
  (let [raw (aio/read-edn-safe (schedules-file) [])]
    (if (sequential? raw) (vec raw) [])))

(defn save-schedules! [entries]
  (let [v (vec entries)]
    (aio/write-private-file! (schedules-file) (pr-str v))
    v))

(defn add-schedule!
  "Register `schedule-id` -> `prompt`. The 3-arity attaches a 5-field
  cron expression: the entry then fires only when the expression
  matched since its last logged run (see due-schedules). Entries
  without one are free-running and fire every tick, as before."
  ([schedule-id prompt] (add-schedule! schedule-id prompt nil))
  ([schedule-id prompt cron-expr]
   (let [cfg (config/load-config)
         entry (cond-> {:schedule/id schedule-id
                        :schedule/prompt prompt
                        ;; config carries no :cwd; an entry registered without
                        ;; one would inherit the daemon's ambient directory —
                        ;; the exact drift launchd WorkingDirectory exists to
                        ;; prevent. Pin registration-time cwd instead.
                        :cwd (or (:cwd cfg) (System/getProperty "user.dir"))
                        :provider (:provider cfg)
                        :model (:model cfg)}
                 (seq cron-expr) (assoc :schedule/cron cron-expr))
         existing (->> (load-schedules)
                       (remove #(= schedule-id (:schedule/id %)))
                       vec)
         entries (conj existing entry)]
     (save-schedules! entries)
     entry)))

(defn update-schedule!
  "Atomically patch an existing schedule entry by `schedule-id` in place
   (preserving :schedule/id and run-log history without delete+recreate, ADR 0117).
   Returns the updated schedule map, or nil if `schedule-id` does not exist."
  [schedule-id patch]
  (let [entries (load-schedules)
        updated (volatile! nil)
        next-entries (mapv (fn [e]
                             (if (= schedule-id (:schedule/id e))
                               (let [e' (merge e (dissoc patch :schedule/id))]
                                 (vreset! updated e')
                                 e')
                               e))
                           entries)]
    (when @updated
      (save-schedules! next-entries)
      @updated)))

(defn remove-schedule! [schedule-id]
  (let [remaining (->> (load-schedules)
                       (remove #(= schedule-id (:schedule/id %)))
                       vec)]
    (save-schedules! remaining)
    remaining))

(defn find-schedule [schedule-id]
  (some #(when (= schedule-id (:schedule/id %)) %) (load-schedules)))

(defn- load-run-log []
  (let [raw (aio/read-edn-safe (runs-file) [])]
    (if (sequential? raw) (vec raw) [])))

(def max-run-log-entries
  "Default cap for `schedule-runs.edn` entries; latest entry per schedule ID is always preserved."
  500)

(defn trim-run-log
  "Keep the newest `max-entries` run-log records while preserving the latest
   record for every distinct `:schedule/id` so infrequent schedules never lose
   their last-run cursor."
  ([entries] (trim-run-log entries max-run-log-entries))
  ([entries max-entries]
   (let [v (vec entries)
         n (count v)
         cap (max 1 (long max-entries))]
     (if (<= n cap)
       v
       (let [tail-start (- n cap)
             tail (subvec v tail-start)
             tail-ids (set (keep :schedule/id tail))
             latest-missing (->> (subvec v 0 tail-start)
                                 (reduce (fn [acc e]
                                           (let [sid (:schedule/id e)]
                                             (if (and sid (not (contains? tail-ids sid)))
                                               (assoc acc sid e)
                                               acc)))
                                         {})
                                 vals)]
         (into (vec latest-missing) tail))))))

(defn- append-run-log! [entry]
  (let [updated (trim-run-log (conj (load-run-log) entry))]
    (aio/write-private-file! (runs-file) (pr-str updated))
    updated))

(defn last-run-times
  "schedule/id -> :at stamp of its most recent run (ISO-8601 instant
  string; due-schedules coerces). Entries are appended chronologically,
  so later entries win the reduce. Runs from before :at stamping
  existed simply carry no time and are ignored."
  []
  (->> (load-run-log)
       (keep (fn [{:keys [schedule/id] :as e}]
               (when (and id (:at e)) [id (:at e)])))
       (reduce (fn [acc [id at]] (assoc acc id at)) {})))

(defn- minute-aligned [zdt]
  (.truncatedTo zdt java.time.temporal.ChronoUnit/MINUTES))

(defn- ->instant
  "Last-run times arrive as Instants (pure callers) or the :at
  strings last-run-times reads back from the log. One seam, both."
  [t]
  (cond
    (instance? java.time.Instant t) t
    (string? t) (java.time.Instant/parse t)
    :else (throw (ex-info "Not a timestamp" {:value t :type (type t)}))))

(defn cron-due?
  "Pure gating: cron `expr` is due when it matched at any minute in
  (last-run, now] — catch-up is just the window closing over missed
  slots. Optional `{:grace-minutes n}` clamps the catch-up start to
  `now - n` minutes so multi-day sleep never triggers stale backfills.
  Never-run schedules are due on the first observed matching minute."
  ([expr last-run now] (cron-due? expr last-run now {}))
  ([expr last-run now {:keys [grace-minutes]}]
   (if last-run
     (let [zone (.getZone now)
           now-min (minute-aligned now)
           raw-from (.plusMinutes (minute-aligned (.atZone last-run zone)) 1)
           from (if (and (integer? grace-minutes) (pos? (long grace-minutes)))
                  (let [floor-t (.minusMinutes now-min (long grace-minutes))]
                    (if (.isBefore raw-from floor-t) floor-t raw-from))
                  raw-from)
           to (.plusMinutes now-min 1)]
       (boolean (seq (cron/matches-in-window expr from to))))
     (cron/match-cron expr now))))

(defn due-schedules
  "Schedules to fire at `now`: those without :schedule/cron always
  (unchanged pre-cron behavior), those with one only when cron-due?
  against their last run time (respecting optional :schedule/grace-minutes)."
  [schedules last-runs now]
  (filter (fn [{:keys [schedule/cron schedule/grace-minutes] :as s}]
            (or (str/blank? cron)
                (cron-due? cron
                           (some-> (get last-runs (:schedule/id s))
                                   ->instant)
                           now
                           (when grace-minutes {:grace-minutes grace-minutes}))))
          schedules))

(defn failure-notice
  "Terse one-line failure notice: schedule id, exit code, and the cause —
   the babashka crash box's `Message:` line when present, else trimmed
   stdout, else a placeholder. Never a stacktrace dump: the topic is the
   reader's surface, a crash box is ledger material."
  [schedule-id exit out err]
  (let [msg-line (some->> err
                          (re-find #"Message:\s*(\S[^\n]*)")
                          (second))
        cause (or (some-> msg-line str/trim)
                  (-> out str/trim not-empty)
                  "no output")]
    (format "❌ %s failed (exit %d): %s" schedule-id exit cause)))

(defn- run-command-lane!
  "Command-shaped schedules never touch an LLM. The prompt lane's job was
  'run this command, make its stdout your final message' — but a model
  asked to parrot can fabricate the parrot instead: rsi-daily's fallback
  model produced three weeks of plausible cycle output with ZERO tool
  calls (session receipts, 2026-09-28), each day's lie seeded by the
  previous one in the shared session history. Direct execution cannot
  lie — stdout is the command's, or the failure is. Optional
  :schedule/deliver-to {:chat-id :thread-id} routes the output through
  the durable outbox to a topic; absent means the ledger is the only
  record, as before. Delivery shape (2026-10-01, owner: 'unacceptable
  format'): a non-zero exit NEVER posts raw stderr — the run ledger
  keeps the full crash, and a deliver-to topic gets one terse
  failure-notice line. A raw babashka crash box in a Telegram topic is
  a failure reaching the reader, not a report reaching him. Lanes that
  deliver their own content (brief posts its document itself) set
  :schedule/deliver-on-success false so operational stdout never posts
  on success either."
  [cfg {:keys [schedule/command cwd schedule/deliver-to schedule/deliver-on-success schedule/timeout-ms] :as _schedule} schedule-id at]
  (let [timeout (long (or timeout-ms 300000))
        argv (cond
               (vector? command) command
               (and platform/windows? (string? command)) (platform/shell-argv command)
               :else ["/bin/sh" "-c" (str command)])
        proc (p/process argv {:dir (or cwd (System/getProperty "user.dir"))
                              :in "" :out :string :err :string :continue true})
        res (deref proc timeout ::timeout)
        timed-out? (= ::timeout res)
        _ (when timed-out? (p/destroy-tree proc) (deref proc 200 nil))
        exit (if timed-out? 124 (:exit res))
        out (let [s (if timed-out? "" (str/trim (str (:out res))))]
              (if (> (count s) 32000) (str (subs s 0 32000) "\n...[truncated]") s))
        err (let [s (if timed-out? (str "Command timed out after " timeout "ms") (str/trim (str (:err res))))]
              (if (> (count s) 16000) (str (subs s 0 16000) "\n...[truncated]") s))
        final (if (zero? exit)
                out
                (failure-notice schedule-id exit out err))
        entry {:schedule/id schedule-id
               :status (if (zero? exit) :ok :failed)
               :at at
               :command command
               :command/exit exit
               :assistant/final final}]
    ;; Deliver on success by default; :schedule/deliver-on-success false
    ;; gates success delivery for self-delivering lanes. A failure with a
    ;; deliver-to still posts the terse notice — silence is how misses
    ;; went unseen for two weeks.
    (when (and deliver-to
               (not (str/blank? final))
               (or (not (zero? exit))
                   (not (false? deliver-on-success))))
      (try
        (let [delivery-text (:text (aci/bounded-with-offload!
                                    final
                                    4000
                                    {:tag (str "schedule_" schedule-id)
                                     :label "[truncated for Telegram]"
                                     :strict-cap? true}))]
          (outbox/enqueue! cfg {:method "sendMessage"
                                :params (cond-> {:chat_id (:chat-id deliver-to)
                                                 :text delivery-text}
                                          (:thread-id deliver-to)
                                          (assoc :message_thread_id (:thread-id deliver-to)))
                                :routing deliver-to}))
        (catch Exception e
          (println (str "command-lane delivery enqueue failed: " (.getMessage e)
                        " @ " (java.time.Instant/now))))))
    (append-run-log! entry)
    {:assistant/final final :command/exit exit :status (:status entry)}))

(defn- prev-probe-hash [schedule-id]
  (->> (load-run-log)
       (filter #(= schedule-id (:schedule/id %)))
       (keep :probe/hash)
       last))

(defn- run-llm-schedule! [cfg schedule schedule-id at probe-hash]
  (let [turn (core/run-turn! (merge cfg
                                    (select-keys schedule [:cwd :provider :model])
                                    {:session/id schedule-id
                                     ;; Scheduled turns are non-interactive: no human
                                     ;; can answer an approval prompt inside a cron lane
                                     ;; (the request just expires and the run fails, as
                                     ;; ai-stock-brief-hourly did hourly). The owner
                                     ;; pre-consented by installing the schedule, and
                                     ;; the constitution still vetoes first — policy
                                     ;; :deny short-circuits before this gate.
                                     :approval/ask (constantly :approved)})
                             (:schedule/prompt schedule))
        log-entry (cond-> {:schedule/id schedule-id
                           :status :ok
                           :at at
                           :assistant/final (:assistant/final turn)}
                    probe-hash (assoc :probe/hash probe-hash))]
    (append-run-log! log-entry)
    turn))

(defn- schedule-lock-file [schedule-id]
  (let [safe (str/replace (str schedule-id) #"[^A-Za-z0-9._-]" "_")]
    (fs/path (config/home) "state" "schedule-locks" (str safe ".lock"))))

(defn- pid-alive? [pid]
  (boolean
   (when (integer? pid)
     (try
       (let [opt (java.lang.ProcessHandle/of (long pid))]
         (and (.isPresent opt)
              (.isAlive ^java.lang.ProcessHandle (.get opt))))
       (catch Exception _ false)))))

(defn- try-create-lock! [lock-path payload-str]
  (fs/create-dirs (fs/parent lock-path))
  (try
    (java.nio.file.Files/write
     (fs/path lock-path)
     (.getBytes ^String payload-str "UTF-8")
     (into-array java.nio.file.OpenOption
                 [java.nio.file.StandardOpenOption/CREATE_NEW
                  java.nio.file.StandardOpenOption/WRITE]))
    true
    (catch java.nio.file.FileAlreadyExistsException _ false)))

(defn- acquire-schedule-lock!
  "Acquire a cross-process lockfile for `schedule-id` via atomic CREATE_NEW.
   Reclaims stale lockfiles whose owning PID is no longer alive (ADR 0095).
   Returns lock-path when acquired, or nil when another live process holds it."
  [schedule-id at]
  (let [lock-path (schedule-lock-file schedule-id)
        payload (pr-str {:pid (.pid (java.lang.ProcessHandle/current))
                         :schedule/id schedule-id
                         :at at})]
    (if (try-create-lock! lock-path payload)
      lock-path
      (let [existing (aio/read-edn-safe lock-path nil)]
        (when-not (pid-alive? (:pid existing))
          (fs/delete-if-exists lock-path)
          (when (try-create-lock! lock-path payload)
            lock-path))))))

(defn run-schedule!
  "Run one schedule by id and log it with an :at stamp — the
   wall-clock instant of the run, the hook the cron gate reads back.
   The 3-arity lets the cron lane stamp the injected clock instead of
   the host's, keeping the log consistent with the window that
   justified the run. Entries with :schedule/command execute directly
   (see run-command-lane!); entries with :schedule/probe gate LLM runs
   via sandboxed zero-AI probes; everything else runs an LLM turn."
  ([cfg schedule-id] (run-schedule! cfg schedule-id (str (java.time.Instant/now))))
  ([cfg schedule-id at]
   (if-let [schedule (find-schedule schedule-id)]
     (if-not (queue-brake/try-acquire! schedule-brake schedule-id)
       {:status :braked
        :schedule/id schedule-id
        :at at
        :reason "queue-depth brake active"}
       (let [lock-path (acquire-schedule-lock! schedule-id at)]
         (if-not lock-path
           (do
             (queue-brake/release! schedule-brake schedule-id)
             {:status :locked
              :schedule/id schedule-id
              :at at
              :reason "schedule already running in another process"})
           (try
             (cond
               (:schedule/command schedule)
               (run-command-lane! cfg schedule schedule-id at)

               (not (str/blank? (str (:schedule/probe schedule))))
               (let [prev-hash (prev-probe-hash schedule-id)
                     probe-res (schedule-probe/run-probe! (:schedule/probe schedule)
                                                          {:prev-hash prev-hash})]
                 (if-not (:wake? probe-res)
                   (do
                     (append-run-log! {:schedule/id schedule-id
                                       :status :probe-skipped
                                       :at at
                                       :probe/hash (:hash probe-res)})
                     {:status :probe-skipped
                      :schedule/id schedule-id
                      :at at
                      :probe probe-res})
                   (run-llm-schedule! cfg schedule schedule-id at (:hash probe-res))))

               :else
               (run-llm-schedule! cfg schedule schedule-id at nil))
             (finally
               (fs/delete-if-exists lock-path)
               (queue-brake/release! schedule-brake schedule-id))))))
     (throw (ex-info (str "Unknown schedule: " schedule-id)
                     {:schedule/id schedule-id})))))

(defn run-all-schedules!
  "Fire what's due. The 1-arity is what the daemon rides: a single
  config arg, wall-clock now. The 2-arity takes `now` explicitly so
  tests (and callers with their own clock) drive the tick. Either way
  cron entries fire only inside their (last-run, now] catch-up
  window; free entries fire every tick. Each schedule is fault-isolated
  so one throwing job never starves subsequent due jobs (ADR 0095)."
  ([cfg] (run-all-schedules! cfg (java.time.ZonedDateTime/now)))
  ([cfg now]
   (let [at (str (.toInstant now))]
     (->> (due-schedules (load-schedules) (last-run-times) now)
          (mapv (fn [{:schedule/keys [id]}]
                  (try
                    (run-schedule! cfg id at)
                    (catch Exception e
                      (let [msg (or (.getMessage e) (str (class e)))
                            entry {:schedule/id id
                                   :status :failed
                                   :at at
                                   :error msg
                                   :assistant/final (str "❌ " id " errored: " msg)}]
                        (append-run-log! entry)
                        entry)))))))))
