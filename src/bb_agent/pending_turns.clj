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

(defn record-start!
  "Persist an in-flight turn entry keyed by :session/id. Preserves existing
   :resume-count if this is a resumed attempt."
  [{:keys [session/id channel chat-id thread-id message-id job-id prompt resume-count update-ids]
    :as entry}]
  (when id
    (let [now (System/currentTimeMillis)
          rec (cond-> {:session/id (str id)
                       :channel channel
                       :prompt (bound-str prompt max-prompt-chars)
                       :started/at-ms now
                       :started/at (str (java.time.Instant/now))
                       :resume-count (long (or resume-count 0))
                       :tools []}
                chat-id (assoc :chat-id chat-id)
                thread-id (assoc :thread-id thread-id)
                message-id (assoc :message-id message-id)
                job-id (assoc :job-id (str job-id))
                (seq update-ids) (assoc :update-ids (vec update-ids))
                (:group? entry) (assoc :group? true))]
      (mutate! #(assoc % (str id) rec))
      rec)))

(defn record-tool!
  "Append one bounded tool completion breadcrumb to an active pending turn."
  [session-id {:keys [tool context ok?]}]
  (when session-id
    (let [sid (str session-id)
          crumb {:tool (bound-str tool 60)
                 :context (bound-str context 120)
                 :ok? (boolean ok?)}]
      (mutate!
       (fn [m]
         (if-let [rec (get m sid)]
           (let [tools (vec (take-last max-tools-per-turn (conj (vec (:tools rec)) crumb)))]
             (assoc-in m [sid :tools] tools))
           m))))))

(defn complete!
  "Remove a pending turn entry upon clean finish or cancellation."
  [session-id]
  (when session-id
    (mutate! #(dissoc % (str session-id))))
  nil)

(defn get-entry
  "Return the current pending turn entry for `session-id`, or nil."
  [session-id]
  (when session-id
    (get (read-store) (str session-id))))

(defn prune-stale!
  "Garbage-collect entries older than `max-age` or already at/past `max-resumes`.
   Returns the number of pruned entries."
  ([] (prune-stale! {}))
  ([{:keys [now-ms max-age]
     :or {now-ms (System/currentTimeMillis)
          max-age max-age-ms}}]
   (let [pruned (volatile! 0)]
     (mutate!
      (fn [m]
        (let [kept (into {}
                         (filter (fn [[_ rec]]
                                   (and (< (long (or (:resume-count rec) 0)) max-resumes)
                                        (<= (- now-ms (long (or (:started/at-ms rec) now-ms))) max-age))))
                         m)]
          (vreset! pruned (- (count m) (count kept)))
          kept)))
     @pruned)))

(defn recoverable
  "Return all non-stale pending turn entries for `channel` (e.g. :telegram, :web)
   that have not exceeded `max-resumes`, oldest first."
  ([channel] (recoverable channel {}))
  ([channel {:keys [now-ms max-age]
             :or {now-ms (System/currentTimeMillis)
                  max-age max-age-ms}}]
   (->> (vals (read-store))
        (filter (fn [rec]
                  (and (= channel (:channel rec))
                       (< (long (or (:resume-count rec) 0)) max-resumes)
                       (<= (- now-ms (long (or (:started/at-ms rec) now-ms))) max-age))))
        (sort-by :started/at-ms)
        (vec))))

(defn bump-resume!
  "Increment :resume-count for `session-id`. If the new count exceeds
   `max-resumes`, deletes the entry and returns nil (crash-loop guard);
   otherwise persists and returns the updated entry."
  [session-id]
  (when session-id
    (let [sid (str session-id)
          result (volatile! nil)]
      (mutate!
       (fn [m]
         (if-let [rec (get m sid)]
           (let [next-count (inc (long (or (:resume-count rec) 0)))]
             (if (> next-count max-resumes)
               (do (vreset! result nil)
                   (dissoc m sid))
               (let [updated (assoc rec
                                    :resume-count next-count
                                    :resumed/at (str (java.time.Instant/now)))]
                 (vreset! result updated)
                 (assoc m sid updated))))
           (do (vreset! result nil) m))))
      @result)))

(defn continuation-prompt
  "Build a context-aware restoration prompt from an interrupted turn record so
   the resumed agent verifies disk/state and continues naturally without blindly
   repeating already-completed side effects."
  [{:keys [prompt tools resume-count]}]
  (let [tool-lines (when (seq tools)
                     (->> tools
                          (map (fn [{:keys [tool context ok?]}]
                                 (str "  - " (if ok? "✓ " "✗ ") tool
                                      (when-not (str/blank? context)
                                        (str " (" context ")")))))
                          (str/join "\n")))]
    (str "[Auto-resume after daemon restart"
         (when (pos? (long (or resume-count 0)))
           (str ", attempt " resume-count "/" max-resumes))
         "]\n"
         "A process restart occurred while you were processing the request below.\n"
         "Inspect current workspace/session state, do NOT blindly repeat already-completed side effects, and continue naturally to completion.\n\n"
         "Original request:\n" (or prompt "")
         (when tool-lines
           (str "\n\nTools already executed before restart:\n" tool-lines)))))
