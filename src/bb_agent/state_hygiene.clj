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
    "memory.edn" "session-summaries.edn" "usage.edn" "usage-index.db"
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
