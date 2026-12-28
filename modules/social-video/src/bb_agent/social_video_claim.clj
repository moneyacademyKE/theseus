(ns bb-agent.social-video-claim
  "Pure claim-phase and bounded-takeover state machine for social video delivery.
   Phase lifecycle: :downloading -> :uploading -> :sent | :failed | :unconfirmed.
   Pre-upload abandoned claims (:downloading) are safe to take over; post-upload
   (:uploading) and absent-phase legacy :sending claims are ambiguous and must
   expire to :unconfirmed without replaying."
  (:import [java.time Duration Instant]
           [java.time.format DateTimeParseException]))

(def default-claim-stale-ms
  "Default staleness window (> 15m download-ms, < 60m hourly watch slot)."
  (* 16 60 1000))

(def terminal-failure-reasons
  "Failure reasons that cannot succeed on retry and may be terminally suppressed."
  #{:unavailable :no-video :unsupported :size :share-link :upload-unconfirmed})

(defn terminal-failure-reason? [reason]
  (contains? terminal-failure-reasons reason))

(defn stale-ms-for-timeout
  "Compute a claim staleness window that outlives the active download budget."
  [download-timeout-ms]
  (if (and (integer? download-timeout-ms) (pos? download-timeout-ms))
    (+ (* 2 (long download-timeout-ms)) 60000)
    default-claim-stale-ms))

(defn- parse-instant-safe [s]
  (when (string? s)
    (try
      (Instant/parse s)
      (catch DateTimeParseException _
        ::invalid))))

(defn claim-timestamp [entry]
  (or (:phase-at entry) (:claimed-at entry) (:sent-at entry)))

(defn claim-stale?
  "True when a claim's timestamp is missing/unparseable or at least stale-ms old."
  [entry ^Instant now-instant stale-ms]
  (let [ts (parse-instant-safe (claim-timestamp entry))]
    (if (instance? Instant ts)
      (>= (.toMillis (Duration/between ^Instant ts now-instant)) (long stale-ms))
      true)))

(defn resolve-now-fn [opts]
  (let [n (:now opts)]
    (cond
      (fn? n) n
      (instance? Instant n) (constantly n)
      :else #(Instant/now))))

(defn- new-claim [job now-str previous]
  (cond-> (assoc job
                 :status :sending
                 :phase :downloading
                 :claimed-at now-str
                 :phase-at now-str
                 :sent-at now-str
                 :attempts (inc (long (or (:attempts previous) 0))))
    previous (assoc :taken-over-from (or (claim-timestamp previous) :unknown))))

(defn expire-claim [entry now-str]
  (assoc entry
         :status :unconfirmed
         :reason :upload-unconfirmed
         :expired-at now-str
         :phase-at now-str))

(defn mark-uploading [entry now-str]
  (assoc entry
         :status :sending
         :phase :uploading
         :phase-at now-str))

(defn mark-sent [entry message-id now-str]
  (assoc entry
         :status :sent
         :phase :sent
         :sent-id message-id
         :sent-at now-str
         :phase-at now-str))

(defn mark-failed [entry reason now-str]
  (assoc entry
         :status :failed
         :phase :failed
         :reason (or reason :processing)
         :phase-at now-str))

(defn mark-unconfirmed [entry now-str]
  (assoc entry
         :status :unconfirmed
         :phase (or (:phase entry) :uploading)
         :reason :upload-unconfirmed
         :phase-at now-str))

(defn evaluate-claim
  "Decide whether to :claim, :expire (without replay), or :skip a channel job.
   Returns {:action :claim|:expire|:skip :entry map-or-nil :outcome map-or-nil}."
  [{:keys [existing already-delivered-elsewhere? job now-instant stale-ms]}]
  (let [now-str (str now-instant)
        status (:status existing)]
    (cond
      (nil? existing)
      (if already-delivered-elsewhere?
        {:action :skip :outcome {:outcome :suppressed :reason :already-sent}}
        {:action :claim :entry (new-claim job now-str nil)})

      (= :sent status)
      {:action :skip :outcome {:outcome :suppressed :reason :already-sent}}

      (= :unconfirmed status)
      {:action :skip :outcome {:outcome :suppressed :reason :unconfirmed}}

      (= :cancelled status)
      {:action :skip :outcome {:outcome :suppressed :reason :cancelled}}

      (= :queued status)
      {:action :skip :outcome {:outcome :in-flight :reason :queued}}

      (= :failed status)
      (if (terminal-failure-reason? (:reason existing))
        {:action :skip :outcome {:outcome :suppressed :reason (:reason existing)}}
        {:action :claim :entry (new-claim job now-str existing)})

      (= :sending status)
      (let [phase (:phase existing)
            stale? (claim-stale? existing now-instant stale-ms)]
        (cond
          (= :downloading phase)
          (if stale?
            {:action :claim :entry (new-claim job now-str existing)}
            {:action :skip :outcome {:outcome :in-flight :reason :downloading}})

          stale?
          {:action :expire
           :entry (expire-claim existing now-str)
           :outcome {:outcome :suppressed :reason :expired-unconfirmed}}

          :else
          {:action :skip :outcome {:outcome :in-flight :reason (or phase :sending)}}))

      :else
      {:action :skip :outcome {:outcome :in-flight :reason (or status :unknown)}})))

(defn exception-outcome
  "Map a delivery exception to a ledger update and structured outcome."
  [send-started? ^Throwable e now-str]
  (let [reason (or (:reason (ex-data e)) :processing)]
    (if send-started?
      {:update-fn #(mark-unconfirmed % now-str)
       :outcome {:outcome :suppressed :reason :upload-unconfirmed
                 :error (ex-message e) :exception e}}
      {:update-fn #(mark-failed % reason now-str)
       :outcome {:outcome (if (terminal-failure-reason? reason) :suppressed :failed)
                 :reason reason :error (ex-message e) :exception e}})))
