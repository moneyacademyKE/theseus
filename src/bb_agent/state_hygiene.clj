(ns bb-agent.state-hygiene
  "Gate on the state/ directory: durable state and known live-runtime
   artifacts only. Scratch (probe scripts, stray logs, .bak files) must
   live in the sibling scratch/ dir — lifetimes do not share a folder.
   Extend durable-entries consciously when adding a new durable file."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def durable-entries
  "Every top-level entry permitted in state/. Three lifetimes:
   durable data (sessions, outbox, ledgers), durable config state
   (offsets, seen-set, memory), and live runtime artifacts (log, pids)."
  #{"sessions" "session-metadata" "session-archive" "cursor-archive"
    ;; The scheduler shipped durable state (schedules.edn registry, its run
    ;; log, the launchd tick log) and ai-brief without touching the contract
    ;; test — a gate nobody updated reddens on the first honest run.
    "schedules.edn" "schedule-runs.edn" "schedule-locks" "schedule-tick.log" "ai-brief"
    ;; Per-session model selections, written by `bb model set` (model.clj).
    ;; Durable by design — a goal-authoring session pinned to a model must
    ;; survive a restart.
    "session-models"
    "group-context" "telegram-replies" "outbox" "rsi" "crystallized" "goal-queue.edn"
    "poller.pid"
    "digest.edn" "what-changed.edn"
    "memory.edn" "session-summaries.edn" "theseus.bdb" "usage.edn" "usage-index.db"
    "telegram-offset.edn" "telegram-seen.edn" "social-video"
    "telegram-poll.log" "telegram-poller.pid" "gateway.pid"
    ;; bk-6121 audit: the live-dir check only ever saw the old default home
    ;; (~/.opencrabs-bb) — never the production home. First honest run
    ;; flagged these two. notify-listen.log: the notify daemon's launchd
    ;; log, same fd contract as telegram-poll.log. telegram-edits/: the
    ;; edited-message seen-cache owned by telegram_notes.clj.
    "notify-listen.log" "telegram-edits"
    ;; Web deck durable state (bk-3eeb): the job lane (queued/running jobs,
    ;; uploads) and the login session table. Same lifetime as sessions —
    ;; a deck restart reloads them; the password rotation clears
    ;; web-sessions.edn's contents by rewrite, not deletion.
    "web-lane.edn" "web-sessions.edn"
    ;; A2A bearer credential, generated once and reused by the bridge.
    "a2a-token"
    ;; Outbound bridge credential: the OpenCrabs A2A api_key, copied
    ;; file-to-file (mode 600, outside the repo) for the a2a_task borrow
    ;; lane (bk-31e2). Same lifetime as a2a-token.
    "a2a-opencrabs-token"
    ;; Approvals lock/state, SQLite memory/search stores, quarantined skill
    ;; proposals, and subagent ledger.
    "approvals.edn" "approvals.edn.lock" "memory.sqlite" "search.db"
    "skill-research" "subagents.edn" "subagents.edn.lock"
    "session-compaction" "plans" "receipts" "checklists" "checkpoints"
    ;; v1.10-v1.30 autonomy & guard durable stores/dirs.
    "timelines" "evals" "recipe-runs" "tool-outputs"
    "review-queue.edn" "review-queue.edn.lock"
    "blackboard.edn" "blackboard.edn.lock"
    "episodic.edn" "episodic.edn.lock"
    "taste.edn" "taste.edn.lock"
    "policy-profiles.edn" "policy-profiles.edn.lock"
    "policy-audit.edn" "policy-audit.edn.lock"
    "skill-outcomes.edn" "skill-outcomes.edn.lock"
    "session-modes.edn" "pending-turns.edn" "orchestrator"
    ;; Durable runtime stores added for RDD journal, knowledge usage, reports,
    ;; background shell jobs, and pre-write safety snapshots.
    "knowledge-usage.ednl" "repl-journal.edn" "repl-journal.edn.lock"
    "reports" "shell-jobs" "brain-snapshots" "code-snapshots"
    ;; Embedded single-binary extracted tools and MTProto userbot session store (ADR 0139).
    "bin" "userbot"})

(defn violations
  "Top-level entries under state-dir that are not allowlisted durable
   entries. Empty when the dir is clean or absent."
  [state-dir]
  (if-not (fs/directory? state-dir)
    []
    (->> (fs/list-dir state-dir)
         (map #(fs/file-name %))
         (remove durable-entries)
         (remove #(str/starts-with? % "."))
         sort
         vec)))

(def goals-durable-entries
  "Top-level FILES permitted in goals/: the run registry. Everything else
   durable in goals/ is a workspace directory. Scratch files (probe output,
   timelines, payloads) must live in the workspace or scratch/ (bk-b1e2)."
  #{"active.edn"})

(defn goals-violations
  "Top-level FILES under goals-dir that are not the registry. Directories
   are workspaces and pass unconditionally; only files can be scratch.
   Empty when the dir is clean or absent."
  [goals-dir]
  (if-not (fs/directory? goals-dir)
    []
    (->> (fs/list-dir goals-dir)
         (filter fs/regular-file?)
         (map #(fs/file-name %))
         (remove goals-durable-entries)
         (remove #(str/starts-with? % "."))
         sort
         vec)))

;; ---------------------------------------------------------------------------
;; Stale CLI thread session locks
;;
;; state/sessions/ accumulates `.cli-thread-<name>.lock` files: the advisory
;; OS-level lock a CLI thread session takes while it rewrites its history.
;; The lock file itself is never deleted on release, so a crash (or a plain
;; exit) leaves a 0-byte orphan behind. Those orphans are harmless but they
;; accumulate, and a stale lock must never be mistaken for a live one.
;;
;; A lock is only prunable when EVERY guard agrees:
;;   - the name matches `.cli-thread-*.lock`
;;   - it is a regular file, not a symlink (never follow a link out of the dir)
;;   - it is 0 bytes (a real lock file never carries content)
;;   - its last-modified time is older than the stale TTL
;;   - no live process currently holds an OS lock on it
;; ---------------------------------------------------------------------------

(def default-stale-lock-ttl-ms
  "Age past which an abandoned 0-byte CLI thread lock file is prunable.
   One hour: long enough to cover a slow turn, short enough that orphans
   do not pile up in state/sessions forever."
  3600000)

(def ^:private cli-thread-lock-name-re
  #"^\.cli-thread-.+\.lock$")

(defn cli-thread-lock-file?
  "True when `path` names a `.cli-thread-*.lock` session lock file."
  [path]
  (boolean (re-matches cli-thread-lock-name-re (fs/file-name path))))

(defn- stat-of
  "Stat `p` as {:mtime epoch-ms :size bytes}; ::unreadable when the file
   vanished between listing and inspection or cannot be inspected at all."
  [p]
  (try
    {:mtime (.toMillis (fs/last-modified-time p))
     :size (fs/size p)}
    (catch Exception _ ::unreadable)))

(defn- with-lock-probe
  "Call `f` while holding an exclusive OS lock on `p`; return nil when
   another live process owns the lock (or the file cannot be opened).
   The lock is released when `f` returns. Doing the delete INSIDE the
   lock is the point: a check-then-unlock-then-delete sequence would let
   a lock come alive between the check and the delete."
  [p f]
  (let [raf (try (java.io.RandomAccessFile. (str p) "rw")
                 (catch Exception _ ::unopened))]
    (when (not= ::unopened raf)
      (let [ch (.getChannel raf)]
        (try
          ;; tryLock returns nil when another process owns the lock and
          ;; throws OverlappingFileLockException when THIS JVM owns it.
          ;; Only a real FileLock means the lock is free for us.
          (let [fl (try (.tryLock ch) (catch Exception _ ::held))]
            (when (and (some? fl) (not= ::held fl)) (f)))
          (finally
            ;; Closing the channel releases the OS lock (ADR 0268).
            (try (.close ch) (catch Exception _ :closed))
            (try (.close raf) (catch Exception _ :closed))))))))

(defn prune-stale-session-locks!
  "Prune abandoned CLI thread lock files from a sessions directory.

   Only 0-byte `.cli-thread-*.lock` files whose last-modified time is
   older than `ttl-ms` AND that no live process currently holds are
   removed. Recent, non-empty, symlinked and currently-held locks are
   kept — a slow turn must never lose its lock. The delete happens while
   the pruner holds the file's own OS lock, so a lock that comes alive
   between the age check and the unlink is never broken.

   Options:
     :dry-run? bool  report what would go without deleting (default false)
     :now-ms long    reference time (default: System/currentTimeMillis)
     :ttl-ms long    stale threshold (default: 3600000)

   Returns {:removed [file-name ...] :kept [file-name ...]
            :dry-run? bool :reasons {file-name keyword}}."
  ([sessions-dir] (prune-stale-session-locks! sessions-dir {}))
  ([sessions-dir {:keys [dry-run? now-ms ttl-ms]
                  :or {dry-run? false
                       now-ms (System/currentTimeMillis)
                       ttl-ms default-stale-lock-ttl-ms}}]
   (if-not (fs/directory? sessions-dir)
     {:removed [] :kept [] :dry-run? (boolean dry-run?) :reasons {}}
     (let [candidates (->> (fs/list-dir sessions-dir)
                           (filter fs/regular-file?)
                           (filter cli-thread-lock-file?)
                           (sort-by str))
           result
           (reduce
            (fn [acc p]
              (let [nm (fs/file-name p)
                    st (stat-of p)
                    keep (fn [acc reason]
                           (-> acc
                               (update :kept conj nm)
                               (update :reasons assoc nm reason)))]
                (cond
                  (fs/sym-link? p)
                  (keep acc :symlink)

                  (= ::unreadable st)
                  (keep acc :vanished)

                  (<= (- (long now-ms) (long (:mtime st))) (long ttl-ms))
                  (keep acc :recent)

                  (not= 0 (long (:size st)))
                  (keep acc :non-empty)

                  dry-run?
                  (if (with-lock-probe p (fn [] :free))
                    (update acc :removed conj nm)
                    (keep acc :locked))

                  :else
                  ;; Delete while holding the lock, re-checking size and age
                  ;; under it: a lock that became live after the age check
                  ;; is kept, not broken.
                  (case (with-lock-probe
                         p
                         (fn []
                           (try
                             (let [st (stat-of p)]
                               (if (and (not= ::unreadable st)
                                        (zero? (long (:size st)))
                                        (> (- (long now-ms) (long (:mtime st))) (long ttl-ms)))
                                 (try (fs/delete-tree p) :removed (catch Exception _ :failed))
                                 :changed))
                             (catch Exception _ :failed))))
                    :removed (update acc :removed conj nm)
                    :failed (keep acc :delete-failed)
                    :changed (keep acc :changed)
                    (keep acc :locked)))))
            {:removed [] :kept [] :reasons {}}
            candidates)]
       (assoc result :dry-run? (boolean dry-run?))))))

(defn sessions-dir
  "The sessions directory inside a Theseus home."
  [home]
  (fs/path home "state" "sessions"))

(defn prune-stale-home-session-locks!
  "Prune abandoned CLI thread locks under `<home>/state/sessions`."
  ([home] (prune-stale-home-session-locks! home {}))
  ([home opts] (prune-stale-session-locks! (sessions-dir home) opts)))

;; ---------------------------------------------------------------------------
;; Stale ephemeral CLI sessions
;;
;; `theseus --new` / `--ephemeral` / THESEUS_CLI_ISOLATE=1 mints a throwaway
;; session at `state/sessions/cli-ephemeral-<12 hex>.edn` (see cli_agent.clj).
;; They are disposable by design, but nothing deletes them, so a busy day of
;; parallel workers leaves a trail of one-shot session logs forever.
;;
;; The pruner touches ONE shape and only when every guard agrees:
;;   - the name matches `cli-ephemeral-*.edn` (default.edn and cli-thread-*
;;     can never match, so durable sessions are out of reach by construction)
;;   - it is a plain file, not a symlink (never follow a link out of the dir,
;;     never delete a directory)
;;   - its last-modified time is strictly older than the TTL (7 days default)
;; ---------------------------------------------------------------------------

(def default-stale-ephemeral-ttl-ms
  "Age past which an abandoned ephemeral CLI session file is prunable.
   Seven days: far longer than any single worker run, short enough that the
   ephemeral trail drains on its own."
  (* 7 86400 1000))

(def ^:private cli-ephemeral-name-re
  #"^cli-ephemeral-.+\.edn$")

(defn cli-ephemeral-session-file?
  "True when `path` names a `cli-ephemeral-*.edn` ephemeral session file."
  [path]
  (boolean (re-matches cli-ephemeral-name-re (fs/file-name path))))

(defn prune-stale-ephemeral-sessions!
  "Delete stale ephemeral CLI session files from a sessions directory.

   Only plain `cli-ephemeral-*.edn` files whose last-modified time is
   strictly older than `ttl-ms` are removed. `default.edn`, `cli-thread-*`
   sessions, symlinks, directories and recent ephemeral sessions are never
   touched — the name gate alone excludes the durable files.

   Options:
     :ttl-ms long    stale threshold (default: 604800000 = 7 days)
     :dry-run? bool  report what would go without deleting (default false)
     :now-ms long    reference time (default: System/currentTimeMillis)

   Returns {:scanned int :pruned [file-name ...] :kept [file-name ...]
            :dry-run? bool :reasons {file-name keyword}}, where `scanned`
   counts the candidate ephemeral files examined, so
   `scanned = (count pruned) + (count kept)`."
  ([sessions-dir] (prune-stale-ephemeral-sessions! sessions-dir {}))
  ([sessions-dir {:keys [dry-run? now-ms ttl-ms]
                  :or {dry-run? false
                       now-ms (System/currentTimeMillis)
                       ttl-ms default-stale-ephemeral-ttl-ms}}]
   (if-not (fs/directory? sessions-dir)
     {:scanned 0 :pruned [] :kept [] :reasons {} :dry-run? (boolean dry-run?)}
     (let [candidates (->> (fs/list-dir sessions-dir)
                           (filter cli-ephemeral-session-file?)
                           (sort-by str))
           result
           (reduce
            (fn [acc p]
              (let [nm (fs/file-name p)
                    st (stat-of p)
                    keep (fn [acc reason]
                           (-> acc
                               (update :kept conj nm)
                               (update :reasons assoc nm reason)))]
                (cond
                  (fs/sym-link? p)
                  (keep acc :symlink)

                  (not (fs/regular-file? p))
                  (keep acc :not-a-file)

                  (= ::unreadable st)
                  (keep acc :vanished)

                  (<= (- (long now-ms) (long (:mtime st))) (long ttl-ms))
                  (keep acc :recent)

                  dry-run?
                  (update acc :pruned conj nm)

                  :else
                  (if (try (fs/delete p) true (catch Exception _ false))
                    (update acc :pruned conj nm)
                    (keep acc :delete-failed)))))
            {:pruned [] :kept [] :reasons {}}
            candidates)]
       (-> result
           (assoc :scanned (+ (count (:pruned result)) (count (:kept result))))
           (assoc :dry-run? (boolean dry-run?)))))))
