(ns bb-agent.pending-turns
  "Durable journal of in-flight chat turns for crash-safe boot auto-resume.

   Mirroring OpenCrabs's pending_requests recovery without new dependencies:
   - `record-start!` persists a turn intent keyed by :session/id BEFORE work begins.
   - `record-tool!` appends a bounded tool-completion breadcrumb so a resumed
     turn knows what already ran before the crash/restart.
   - `complete!` removes the entry on clean finish or cancellation.
   - `recoverable` returns non-stale entries for a channel on boot.
   - `bump-resume!` increments :resume-count and drops entries that exceed
     `max-resumes` (default 2) so a poison turn can never crash-loop on boot.

   All writes serialize under a FileChannel lock via `atomic-io`."
  (:require [babashka.fs :as fs]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [clojure.string :as str]))

(def max-resumes 2)
(def max-age-ms (* 6 60 60 1000)) ; 6 hours
(def max-tools-per-turn 24)
(def max-prompt-chars 4000)
(def max-images 6)

(defn- state-path []
  (str (fs/path (config/home) "state" "pending-turns.edn")))

(defn- lock-path []
  (str (fs/path (config/home) "state" ".pending-turns.lock")))

(defn- bound-str [s cap]
  (let [s (str (or s ""))]
    (if (> (count s) cap)
      (str (subs s 0 cap) "…")
      s)))

(defn- read-store []
  (let [data (aio/read-edn-safe (state-path) {})]
    (if (map? data) data {})))

(defn- write-store! [m]
  (aio/write-private-file! (state-path) (pr-str m)))

(defn- mutate! [f]
  (fs/create-dirs (fs/path (config/home) "state"))
  (aio/with-file-lock (lock-path)
    (fn []
      (let [cur (read-store)
            nxt (f cur)]
        (write-store! nxt)
        nxt))))

(defn- current-pid []
  (.pid (java.lang.ProcessHandle/current)))

(defn- pid-alive? [pid]
  (boolean
   (when (integer? pid)
     (try
       (let [opt (java.lang.ProcessHandle/of (long pid))]
         (and (.isPresent opt)
              (.isAlive ^java.lang.ProcessHandle (.get opt))))
       (catch Exception _ false)))))

(def ^:private restart-header "[Auto-resume after daemon restart")
(def ^:private restart-preface
  (str "]\nA process restart occurred while you were processing the request below.\n"
       "Inspect current workspace/session state, do NOT blindly repeat already-completed side effects, and continue naturally to completion.\n\n"
       "Original request:\n"))

(defn surviving-images
  "Return journaled images whose files still exist."
  [images]
  (filterv (fn [{:keys [path]}]
             (and (string? path) (not (str/blank? path))
                  (.isFile (java.io.File. path))))
           images))

(defn- recoverable-input? [{:keys [prompt] :as entry}]
  (let [text (when (string? prompt) prompt)]
    ;; Older workers journaled the rendered envelope, sometimes in a different
    ;; topic. It is not original input and its original route is not known.
    (and (not (and text (str/starts-with? text restart-header)
                   (str/includes? text restart-preface)))
         (or (not (str/blank? text)) (seq (surviving-images (:user/images entry)))))))

(defn record-start!
  "Persist a fresh in-flight turn keyed by :session/id. Stamps :owner/pid and
   :updated/at-ms for zombie-turn liveness tracking (ADR 0107). A replay claims
   the existing record with bump-resume! instead of saving its rendered prompt."
  [{:keys [session/id channel chat-id thread-id message-id job-id prompt resume-count update-ids images]
    :as entry}]
  (when id
    (let [now (System/currentTimeMillis)
          now-iso (str (java.time.Instant/now))
          rec (cond-> {:session/id (str id)
                       :channel channel
                       :owner/pid (current-pid)
                       :prompt (bound-str prompt max-prompt-chars)
                       :started/at-ms now
                       :started/at now-iso
                       :updated/at-ms now
                       :updated/at now-iso
                       :resume-count (long (or resume-count 0))
                       :tools []}
                chat-id (assoc :chat-id chat-id)
                thread-id (assoc :thread-id thread-id)
                message-id (assoc :message-id message-id)
                job-id (assoc :job-id (str job-id))
                (seq update-ids) (assoc :update-ids (vec update-ids))
                (:group? entry) (assoc :group? true)
                ;; 2026-12-09: an image turn that dies mid-flight must come back
                ;; with its images. Without this a resumed turn keeps the text
                ;; note describing a photo the model can no longer see, and the
                ;; answer degrades to "I can't read the attached image".
                (seq images) (assoc :user/images (mapv #(select-keys % [:kind :path :mime-type])
                                                       (take max-images images))))]
      (mutate! #(assoc % (str id) rec))
      rec)))

(defn record-tool!
  "Append one bounded tool completion breadcrumb to an active pending turn and
   advance :updated/at-ms as a semantic progress heartbeat."
  [session-id {:keys [tool context ok?]}]
  (when session-id
    (let [sid (str session-id)
          now (System/currentTimeMillis)
          now-iso (str (java.time.Instant/now))
          crumb {:tool (bound-str tool 60)
                 :context (bound-str context 120)
                 :ok? (boolean ok?)}]
      (mutate!
       (fn [m]
         (if-let [rec (get m sid)]
           (let [tools (vec (take-last max-tools-per-turn (conj (vec (:tools rec)) crumb)))]
             (assoc m sid (assoc rec :tools tools :updated/at-ms now :updated/at now-iso)))
           m))))))

(defn- matches? [entry expected]
  (every? (fn [[k v]] (= v (get entry k))) expected))

(defn complete!
  "Remove a finished turn. With expected fields, leave other checkpoints alone."
  ([session-id] (complete! session-id {}))
  ([session-id expected]
   (when session-id
     (let [sid (str session-id)]
       (mutate! #(if (matches? (get % sid) expected) (dissoc % sid) %))))
   nil))

(defn get-entry
  "Return the current pending turn entry for `session-id`, or nil."
  [session-id]
  (when session-id
    (get (read-store) (str session-id))))

(defn- stale-entry?
  [rec {:keys [now-ms max-age max-idle-ms check-pid?]
        :or {now-ms (System/currentTimeMillis)
             max-age max-age-ms
             check-pid? true}}]
  (let [started (long (or (:started/at-ms rec) now-ms))
        updated (long (or (:updated/at-ms rec) started))
        owner-pid (:owner/pid rec)]
    (or (>= (long (or (:resume-count rec) 0)) max-resumes)
        (> (- (long now-ms) started) (long max-age))
        (and max-idle-ms (> (- (long now-ms) updated) (long max-idle-ms)))
        (and check-pid? owner-pid (not (pid-alive? owner-pid))))))

(defn stale-entries
  "Read-only diagnosis of zombie/stale pending-turn session IDs (dead :owner/pid,
   exceeded :max-age, exceeded :max-idle-ms, or at/past max-resumes)."
  ([] (stale-entries {}))
  ([opts]
   (->> (read-store)
        (filter (fn [[_ rec]] (stale-entry? rec opts)))
        (map first)
        sort
        vec)))

(defn prune-stale!
  "Garbage-collect entries that are older than `max-age`, idle beyond optional
   `max-idle-ms`, owned by a dead `:owner/pid`, or at/past `max-resumes`.
   Returns the number of pruned entries."
  ([] (prune-stale! {}))
  ([{:keys [now-ms max-age max-idle-ms check-pid?]
     :or {now-ms (System/currentTimeMillis)
          max-age max-age-ms
          check-pid? true}}]
   (let [opts {:now-ms now-ms :max-age max-age :max-idle-ms max-idle-ms :check-pid? check-pid?}
         pruned (volatile! 0)]
     (mutate!
      (fn [m]
        (let [kept (into {} (remove (fn [[_ rec]] (stale-entry? rec opts)) m))]
          (vreset! pruned (- (count m) (count kept)))
          kept)))
     @pruned)))

(defn recoverable
  "Return recent replayable checkpoints for channel, oldest first. During boot
   the old process is expected to be dead; age and retry caps still apply."
  ([channel] (recoverable channel {}))
  ([channel opts]
   (let [opts (assoc opts :check-pid? false)]
     (->> (vals (read-store))
          (filter #(and (= channel (:channel %))
                        (not (stale-entry? % opts))
                        (recoverable-input? %)))
          (sort-by :started/at-ms)
          vec))))

(defn bump-resume!
  "Claim a replayable checkpoint at worker start, optionally matching route or
   job fields. Keep the original input, age and breadcrumbs; update ownership,
   heartbeat and retry count. Stale/capped records are retired."
  ([session-id] (bump-resume! session-id {}))
  ([session-id expected]
   (when session-id
     (let [sid (str session-id)
           now (System/currentTimeMillis)
           now-iso (str (java.time.Instant/now))
           result (volatile! nil)]
       (mutate!
        (fn [m]
          (let [rec (get m sid)]
            (cond
              (not (and rec (matches? rec expected))) m
              (stale-entry? rec {:check-pid? false :now-ms now}) (dissoc m sid)
              (not (recoverable-input? rec)) m
              :else (let [updated (-> rec
                                      (update :resume-count (fnil inc 0))
                                      (assoc :owner/pid (current-pid)
                                             :updated/at-ms now
                                             :updated/at now-iso
                                             :resumed/at now-iso))]
                      (vreset! result updated)
                      (assoc m sid updated))))))
       @result))))

(defn continuation-prompt
  "Build a context-aware restoration prompt from an interrupted turn record so
   the resumed agent verifies disk/state and continues naturally without blindly
   repeating already-completed side effects."
  [{:keys [prompt tools resume-count] :as entry}]
  (when (recoverable-input? entry)
    (let [tool-lines (when (seq tools)
                       (->> tools
                            (map (fn [{:keys [tool context ok?]}]
                                   (str "  - " (if ok? "✓ " "✗ ") tool
                                        (when-not (str/blank? context)
                                          (str " (" context ")")))))
                            (str/join "\n")))]
      (str restart-header
           (when (pos? (long (or resume-count 0)))
             (str ", attempt " resume-count "/" max-resumes))
           restart-preface
           (if (and (string? prompt) (not (str/blank? prompt)))
             prompt "[Images attached to the original request.]")
           (when tool-lines
             (str "\n\nTools already executed before restart:\n" tool-lines))))))
