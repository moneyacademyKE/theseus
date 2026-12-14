(ns bb-agent.outbox
  "Durable outbox for outbound effects.

   A message intent is persisted BEFORE it is attempted: enqueue writes one
   EDN file, the sender attempts delivery, and only a confirmed API success
   acks (deletes) the file. A process that dies mid-send therefore loses
   nothing — the next drain (boot or poll cycle) re-attempts whatever is
   still on disk.

   Semantics: AT-LEAST-ONCE. The crash window between a successful send and
   its ack can produce a rare duplicate; a duplicate beats a silent loss,
   and the window is nanoseconds. Stated, not hidden.

   Poison discipline mirrors goal_bridge/drain-outcomes!: a corrupt file is
   skipped (kept for inspection), never allowed to kill the poll loop.
   A record that fails `max-attempts` drains moves to dead/ with a loud log
   line — failure is data, not silence.

   This namespace owns QUEUE MECHANICS ONLY. Transport is injected by the
   caller (the poller supplies delivery/post-api), so the outbox never
   depends on the delivery layer and stays trivially testable."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(def max-attempts 5)
(def drain-batch-size 20)

(defn root-for
  "Outbox directory for this config. `:outbox-root` in cfg wins (tests,
   isolated runners); otherwise the live home's state dir."
  [cfg]
  (or (:outbox-root cfg) (str (config/home) "/state/outbox")))

(defn- file-for [cfg id] (str (root-for cfg) "/" id ".edn"))

(declare pending)

(defn enqueue!
  "Persist one outbound intent. Returns its id. Optional `:grace-ms` sets an
   initial `:next-attempt/at` window so periodic `drain!` will not double-send
   an intent whose live HTTP call is still in flight. Optional
   `:idempotency-key` deduplicates against pending intents and returns the
   existing intent's id without writing a duplicate file (ADR 0127)."
  [cfg record]
  (let [idem-key (:idempotency-key record)
        existing (when (and (string? idem-key) (not (str/blank? idem-key)))
                   (some (fn [{:keys [record]}]
                           (when (and (map? record) (= idem-key (:idempotency-key record)))
                             record))
                         (pending cfg)))]
    (if existing
      (:id existing)
      (let [id (str (random-uuid))
            now-ms (System/currentTimeMillis)
            grace-ms (:grace-ms record)
            record (cond-> (merge {:id id :attempts 0
                                   :created/at (str (java.time.Instant/ofEpochMilli now-ms))}
                                  (dissoc record :grace-ms))
                     (and (number? grace-ms) (pos? (long grace-ms)))
                     (assoc :next-attempt/at (+ now-ms (long grace-ms))))]
        (fs/create-dirs (root-for cfg))
        (aio/write-private-file! (file-for cfg id) (pr-str record))
        id))))

(defn ack!
  "Confirmed delivery consumes the intent. Idempotent: a missing file is
   already acked."
  [cfg id]
  (fs/delete-if-exists (file-for cfg id)))

(defn pending
  "All pending [file record] pairs, oldest first. Unparseable files yield
   ::poison markers so the caller can log-and-skip without dying."
  [cfg]
  (let [root (root-for cfg)]
    (if-not (fs/directory? root)
      []
      (->> (fs/glob root "*.edn")
           (filter fs/regular-file?)
           (keep (fn [f]
                   (try
                     (let [r (edn/read-string (slurp (str f)))]
                       (if (and (map? r) (:id r) (:method r))
                         {:file f :record r}
                         {:file f :record ::poison}))
                     (catch java.nio.file.NoSuchFileException _ nil)
                     (catch Exception _ {:file f :record ::poison}))))
           (sort-by #(get-in % [:record :created/at] ""))
           (vec)))))

(defn pending-count
  "Cheap probe for health reporting: pending files, no parsing."
  [cfg]
  (let [root (root-for cfg)]
    (if (fs/directory? root)
      (count (fs/glob root "*.edn"))
      0)))

(defn dead-dir
  "Dead-letter directory for this outbox config."
  [cfg]
  (str (root-for cfg) "/dead"))

(def default-dead-ttl-ms (* 14 24 3600 1000))

(defn prune-dead!
  "Expire dead-letter files older than `:max-age-ms` (default 14 days).
   Dry-run when `:apply?` is false. Returns {:expired N :pruned N :remaining M}."
  ([cfg] (prune-dead! cfg {}))
  ([cfg {:keys [apply? max-age-ms now-ms]
         :or {apply? true
              max-age-ms default-dead-ttl-ms
              now-ms (System/currentTimeMillis)}}]
   (let [d (dead-dir cfg)]
     (if-not (fs/directory? d)
       {:expired 0 :pruned 0 :remaining 0}
       (let [files (vec (filter fs/regular-file? (fs/glob d "*.edn")))
             expired (filterv #(> (- (long now-ms) (.toMillis (fs/last-modified-time %)))
                                  (long max-age-ms))
                              files)
             pruned (if apply?
                      (count (keep (fn [f] (when (fs/delete-if-exists f) f)) expired))
                      0)]
         {:expired (count expired)
          :pruned pruned
          :remaining (- (count files) pruned)})))))

(defn dead-count
  "Cheap probe for health reporting: dead-letter files, no parsing."
  [cfg]
  (let [d (dead-dir cfg)]
    (if (fs/directory? d)
      (count (fs/glob d "*.edn"))
      0)))

(defn dead-letters
  "All dead-letter {:file :record} pairs, oldest first. Unparseable files yield
   :record ::poison so callers can surface them without crashing."
  [cfg]
  (let [d (dead-dir cfg)]
    (if-not (fs/directory? d)
      []
      (->> (fs/glob d "*.edn")
           (filter fs/regular-file?)
           (map (fn [f]
                  (try
                    (let [r (edn/read-string (slurp (str f)))]
                      (if (and (map? r) (:id r) (:method r))
                        {:file f :record r}
                        {:file f :record ::poison}))
                    (catch Exception _ {:file f :record ::poison}))))
           (sort-by #(get-in % [:record :created/at] ""))
           vec))))

(defn dead-summary
  "Group dead-letter records by `:dead/reason` and count `:poison` files.
   On-demand forensic summary; use `dead-count` for cheap hot-path probes."
  [cfg]
  (reduce
   (fn [acc {:keys [record]}]
     (if (= ::poison record)
       (-> acc (update :total inc) (update :poison inc))
       (let [reason (or (:dead/reason record) "unknown")]
         (-> acc
             (update :total inc)
             (update-in [:by-reason reason] (fnil inc 0))))))
   {:total 0 :poison 0 :by-reason {}}
   (dead-letters cfg)))

(defn replay-dead!
  "Move every valid dead-letter record back to the pending outbox with
   :attempts reset to 0 and :next-attempt/at, :dead/reason, :dead/at cleared
   so the next drain retries it cleanly. Poison/corrupt files stay in dead/
   for inspection. Returns {:replayed n :skipped-poison m}."
  [cfg]
  (let [items (dead-letters cfg)]
    (fs/create-dirs (root-for cfg))
    (reduce
     (fn [acc {:keys [file record]}]
       (if (= ::poison record)
         (update acc :skipped-poison inc)
         (let [reset-rec (-> record
                             (assoc :attempts 0
                                    :replayed/at (str (java.time.Instant/now)))
                             (dissoc :next-attempt/at :dead/reason :dead/at))
               dest (file-for cfg (:id reset-rec))]
           (aio/write-private-file! dest (pr-str reset-rec))
           (fs/delete-if-exists file)
           (update acc :replayed inc))))
     {:replayed 0 :skipped-poison 0}
     items)))

(defn purge-dead!
  "Operator escape hatch to remove dead-letter files (e.g. permanently dead
   chats or leaked test payloads). Opt-in; supports `:apply? false` dry-run and
   optional case-insensitive `:reason-substring` filter.
   Returns {:matched N :purged M :remaining K}."
  ([cfg] (purge-dead! cfg {}))
  ([cfg {:keys [apply? reason-substring] :or {apply? true}}]
   (let [items (dead-letters cfg)
         needle (when (and (string? reason-substring) (not (str/blank? reason-substring)))
                  (str/lower-case reason-substring))
         matches (if-not needle
                   items
                   (filterv (fn [{:keys [record]}]
                              (let [r (if (= ::poison record)
                                        "poison"
                                        (str/lower-case (str (or (:dead/reason record) ""))))]
                                (str/includes? r needle)))
                            items))
         purged (if apply?
                  (count (filter (fn [{:keys [file]}] (fs/delete-if-exists file)) matches))
                  0)]
     {:matched (count matches)
      :purged purged
      :remaining (- (count items) purged)})))

(defn mark-attempt!
  "Bump the attempt counter on a persisted intent, by id. Returns the new
   count, or 0 if the file was concurrently drained or corrupted."
  [cfg id]
  (let [f (file-for cfg id)
        record (aio/read-edn-safe f nil)]
    (if (map? record)
      (let [attempts (inc (long (or (:attempts record) 0)))]
        ;; The in-flight live attempt has now finished (failed), so clear any
        ;; in-flight `:next-attempt/at` grace window — the next drain is free
        ;; to retry immediately without double-sending.
        (aio/write-private-file! f (pr-str (-> record
                                               (dissoc :next-attempt/at)
                                               (assoc :attempts attempts
                                                      :last-attempt/at (str (java.time.Instant/now))))))
        attempts)
      0)))

(defn- dead!
  "Move a file out of circulation, loudly. `reason` is the truthful cause —
   exhausted retries, terminal delivery error, or unreadable bytes.
   Valid records persist `:dead/reason` and `:dead/at` atomically so forensics
   survive restarts; `:unreadable` poison files move raw bytes untouched."
  [cfg file record reason]
  (let [dead-dir (str (root-for cfg) "/dead")
        dest (str dead-dir "/" (:id record) ".edn")
        now-str (str (java.time.Instant/now))]
    (fs/create-dirs dead-dir)
    (if (= :unreadable (:method record))
      (fs/move file dest {:replace-existing true})
      (do
        (aio/write-private-file! dest (pr-str (assoc record
                                                     :dead/reason reason
                                                     :dead/at now-str)))
        (fs/delete-if-exists file)))
    (println (str "OUTBOX DEAD-LETTER: " (:method record)
                  " to chat " (get-in record [:routing :chat-id])
                  " — " reason " — kept in "
                  dead-dir " @ " now-str))
    (flush)))

(def default-backoff-ms
  "Default exponential backoff schedule (ms) for live outbox drains:
   5s → 15s → 45s → 135s → 300s (~8.3 minutes before dead-lettering)."
  [5000 15000 45000 135000 300000])

(defn- backoff-delay-ms [cfg attempts]
  (when-let [schedule (:outbox-backoff-ms cfg)]
    (when (seq schedule)
      (long (nth schedule (min (dec (max 1 attempts)) (dec (count schedule))))))))

(defn- mark-file-attempt!
  "Bump the attempt counter on a listed file, using the record already in
   hand — no re-read, so the ack/delete race below cannot lose the count.
   When :outbox-backoff-ms is configured, stamps :next-attempt/at so brief
   outages do not burn all attempts in 10 seconds."
  [cfg file record now-ms]
  (let [attempts (inc (long (or (:attempts record) 0)))
        delay-ms (backoff-delay-ms cfg attempts)
        updated (cond-> (assoc record
                               :attempts attempts
                               :last-attempt/at (str (java.time.Instant/now)))
                  delay-ms (assoc :next-attempt/at (+ now-ms delay-ms)))]
    (aio/write-private-file! (str file) (pr-str updated))
    attempts))

(defn terminal-error?
  "True for a permanent rejection, rather than an exhausted inline attempt.
   Telegram 5xx, timeouts, and rate limits remain eligible for outbox retry."
  [^Throwable e]
  (let [d (ex-data e)]
    (if (:telegram/delivery? d)
      (let [status (:failure/status d)]
        (and (number? status) (<= 400 status 499) (not (#{408 429} status))))
      (boolean
       (or (= :terminal (:kind d))
           (:terminal? d)
           (str/includes? (str/lower-case (str (.getMessage e))) "terminal"))))))

(defn drain!
  "Attempt every pending intent (oldest first, capped per call) through the
   injected `attempt-fn` — a fn of one record that returns on success and
   throws on failure. Success acks; failure bumps the attempt counter, and
   the record that exhausts max-attempts becomes a dead letter. Poison files
   are logged and skipped. When :outbox-backoff-ms is present in cfg,
   records whose :next-attempt/at is in the future are skipped (:skipped n).
   Returns {:sent n :deferred n :dead n :poison n} (plus :skipped when > 0)."
  [cfg attempt-fn]
  (let [now-ms ((or (:outbox-now-fn cfg) #(System/currentTimeMillis)))
        batch (take drain-batch-size (pending cfg))
        res (reduce
             (fn [acc {:keys [file record]}]
               (cond
                 (= ::poison record)
                 ;; Poison can never succeed — it cannot even be read. Dead-letter
                 ;; on first sight instead of logging every poll cycle forever.
                 (do (dead! cfg file {:id (-> file fs/file-name (str/replace #"\.edn$" ""))
                                      :method :unreadable
                                      :routing {}}
                            "unreadable bytes (poison)")
                     (update acc :poison inc))

                 (and (:next-attempt/at record)
                      (< now-ms (long (:next-attempt/at record))))
                 (update acc :skipped (fnil inc 0))

                 :else
                 (try
                   (attempt-fn record)
                   ;; Delete the FILE that earned the success — never a recomputed
                   ;; path. A mismatched :id cannot strand the file into endless
                   ;; redelivery this way.
                   (fs/delete-if-exists file)
                   (update acc :sent inc)
                   (catch Exception e
                     (if (terminal-error? e)
                       (do
                         (dead! cfg file record (str "terminal error: " (.getMessage e)))
                         (update acc :dead inc))
                       (let [attempts (mark-file-attempt! cfg file record now-ms)
                             next-acc (if (>= attempts max-attempts)
                                        (do (dead! cfg file record
                                                   (str "gave up after " max-attempts " attempts"))
                                            (update acc :dead inc))
                                        (do (println (str "outbox: deferred " (:method record)
                                                          " (attempt " attempts "/" max-attempts
                                                          "): " (.getMessage e)
                                                          " @ " (java.time.Instant/now)))
                                            (flush)
                                            (update acc :deferred inc)))]
                         (if (:outbox-backoff-ms cfg)
                           ;; Circuit-break the rest of this drain tick so a
                           ;; dead API doesn't multiply timeout latency by batch size.
                           (reduced (assoc next-acc :circuit-broken? true))
                           next-acc)))))))
             {:sent 0 :deferred 0 :dead 0 :poison 0}
             batch)]
    res))
