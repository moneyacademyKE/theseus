# ADR 0047 — Deadcode Prune & Remaining Autonomy Wiring (`v1.31.0`)

- **Status:** Accepted & Shipped (`v1.31.0`, 2026-12-03)
- **Deciders:** Theseus maintainers
- **Supersedes / Follows:** [ADR 0046](0046-v1-30-0-full-autonomy-nervous-system.md)

## Context & Problem Statement

Following `v1.30.0` (where 20 autonomy subsystems were wired into the live execution loop), an exhaustive AST-level deadcode sweep (`clj-kondo --analysis --config {:output {:format :json :analysis ...}}`) plus a Web JS/CSS import/export pass, `scripts/` cross-reference check, and live `~/Library/LaunchAgents/com.theseus.*` / `state/schedules.edn` scan surfaced four categories of unreferenced or benched code:

1. **9 benched production modules (`862 LOC`)** only imported by tests (`0` production callers).
2. **1 duplicate progress publisher (`48 LOC`, `bb-agent.progress-pub`)** only aliased by two dead `def`s in `telegram_flow.clj` (which already implements its own `:async? true` single-worker coalescer and secret scrubber).
3. **29 unreferenced Clojure public vars**, **3 dead Web JS functions**, **7 over-exported internal Web JS helpers**, and **2 literal `.bak` fossil files** in `scripts/`.
4. **14 unreferenced scripts** in `scripts/`, of which **2** were live (`scripts/watchdog_briefs.clj` in `com.theseus.watchdog-briefs.plist`, `scripts/dispatch_goal.bb` in `state/schedules.edn`), **2** were operator utilities/docs (`scripts/relaunch_goal.clj`, `scripts/probe_reload.bb`), and **10** were dead one-off probes / completed experiment scripts.

---

## Rich Hickey Wire-vs-Prune Gap Analysis

| Candidate | Gap vs OpenCrabs / Live Runtime | Decision | Rationale & Tradeoff |
|---|---|---|---|
| `bb-agent.shell-lexer` | `process.clj` used prefix allowlists/denylists only; quoted/heredoc strings vs real destructive commands needed linear-time lexing | **WIRE** (`autonomy_wiring/pre-tool-gate` -> `:shell-safety`) | Zero-allocation state machine catches `rm -rf /`, `dd` to block devices, `mkfs`, fork bombs, and unclosed syntax fail-closed while allowing safe quoted commits. |
| `bb-agent.action-receipts` | No monthly `0600` receipt audit trail or narration claim-vs-receipt check on turn completion | **WIRE** (`autonomy_wiring/post-tool-pipeline` + `on-turn-finished!`) | Closes "I sent the email" hallucinated completion claims with deterministic tool-evidence checks and appends sanitized JSONL receipts under `state/receipts/`. |
| `bb-agent.schedule-probe` | LLM cron schedules burned inference tokens even when environment output hadn't changed | **WIRE** (`schedule/run-schedule!` when `:schedule/probe` present) | Runs zero-AI probe (under macOS Seatbelt when available) and skips `core/run-turn!` unless output hash changes or `{"wakeAgent": true}` is emitted. Eliminates `run-probe!` from dead vars too. |
| `bb-agent.retention` | `state/policy-audit.edn` grew unbounded with heavy `:body` payloads | **WIRE** (`self_heal/diagnose` + `heal!`) | Two-horizon pruning (90d heavy `:body` strip, 180d record expiry) keeps audit ledgers bounded automatically on boot/heal. |
| `bb-agent.run-timing` | Orchestrator runs lacked active vs wait interval-union timing telemetry | **WIRE** (`orchestrator/execute-phases!`) | Emits `:node/started`/`succeeded`/`failed` & `:run/*` events and attaches `:timing {:execution-ms :wall-ms :waiting-ms :executing?}` on run completion. |
| `bb-agent.batch-checklist` | Superseded by git-native DAG task tracking in `bb-agent.beads` | **PRUNE** (delete module + 2 dedicated tests) | Eliminates 101 LOC + duplicate checklist persistence (`beads_task` already handles multi-step work + dependencies). |
| `bb-agent.warm-compaction` | Idle-gap background timer unintegrated; superseded by `compression.clj` + `context_budget.clj` | **PRUNE** (delete module + 1 dedicated test) | Removes 67 LOC of speculative thread scheduling that conflicted with turn-lane serialization. |
| `bb-agent.deliverable-check` | Redundant zero-tool LLM critic pass alongside `review_queue.clj`, `anti_slop.clj`, and `turn_integrity.clj` | **PRUNE** (delete module + 1 dedicated test) | Removes 54 LOC duplicate verification surface. |
| `bb-agent.memory-dream` | Batch transcript analyzer superseded by live `episodic.clj` pack/distill loop | **PRUNE** (delete module + 2 dedicated tests) | Removes 106 LOC duplicate memory distiller. |
| `bb-agent.progress-pub` | 1-slot coalescer + scrubber duplicated inside `telegram_flow.clj` (`:async? true`) | **PRUNE** (delete module + 1 test sub-block) | Removes 48 LOC duplicate; `telegram_flow.clj` owns live flow coalescing & redaction directly. |

---

## Complexity vs. Utility Matrix

| Change Class | Complexity | Operational Utility | Choice |
|---|---|---|---|
| Wire `shell-lexer`, `action-receipts`, `schedule-probe`, `retention`, `run-timing` | Low–Medium (pure fns, clean seams) | High (safety floor, audit trail, zero-AI cron gate, disk hygiene, telemetry) | **Shipped (Red/Green TDD)** |
| Delete 5 redundant modules + 28 dead public CLJ vars + 3 dead JS fns + 7 redundant JS exports | Negative (removes ~800+ LOC) | High (shrinks binary, eliminates dead-API confusion and stale mental model) | **Pruned cleanly** |
| Delete 12 dead/`.bak` scripts while preserving live launchd/schedule/doc scripts | Trivial | High (clean `scripts/` with zero broken crons or LaunchAgents) | **Pruned selectively** |

---

## Decisions Made

1. **Pruned 28 Dead Clojure Public Vars** (0 prod, 0 test, 0 `bb.edn` callers):
   - `aci/compress-edn` (+ unused `clojure.edn` require), `approval/telegram-approval-command?`, `beads/get-bead`, `beads/reopen-bead!`, `beads/worktree-prune!`, `brief/scanner-type`, `brief-universe/fetch-token-price`, `brief-universe/token-for`, `compression/clear-checkpoint!`, `doctor/has-warnings?`, `goal.git/next-tag`, `goal-bridge/watcher-max-polls`, `goal-bridge/baseline-clean?`, `hooks/valid-events`, `hot-reload/run-once!`, `queue-brake/current-depth`, `rsi/triage-posterior-rate`, `rsi-learn/same-repo?`, `session-lane/active-sessions`, `telegram-cockpit/orchestrator-keyboard`, `telegram-flow/sanitize-status`, `telegram-flow/create-nonblocking-publisher`, `telegram-upload/preflight-extensions`, `telegram-upload/preflight-max-bytes`, `time-travel/preview-restore`, `tool.common/stringify-path`, `truncation/max-continuation-attempts`, `web-search/refresh!`.
   - (`schedule-probe/run-probe!` was the 29th candidate and is now **wired** in `bb-agent.schedule/run-schedule!`.)
2. **Pruned Web JS Dead Code & Over-Exports:**
   - Removed dead functions `nextPage` ([paging.js](../../web/js/paging.js)), `scheduleCount` & `deleteSchedule` + unused `del` import ([schedules.js](../../web/js/schedules.js)).
   - Dropped unnecessary `export` keyword on internal-only helpers: `setToken` (`api.js`), `elapsedLabel` (`cockpit-jobs.js`), `closeTopLayer` (`command-palette.js`), `refreshModelHud` (`deck-drawers.js`), `startRecording` (`media.js`), `createSchedule` (`schedules.js`), `setLed` (`state.js`).
3. **Pruned 12 Unreferenced Scripts & `.bak` Fossils:**
   - Removed `goal_watch.bb.bak-20261019`, `send_document.bb.bak-20261019`, `probe_a2a_client.bb`, `probe_browser.bb`, `probe_mcp.bb`, `probe_net_search.bb`, `probe_universe.bb`, `probe_vision.bb`, `dogfood_evidence.bb`, `register_stress_check.bb`, `verify_parallel.bb`, `watch_parallel.bb`.
   - Preserved live runtime/doc scripts: `watchdog_briefs.clj`, `dispatch_goal.bb`, `send_document.bb`, `relaunch_goal.clj`, `probe_reload.bb`.

---

## Before vs. After Empirical AST Measurements

| Metric | Before (`v1.30.0`) | After (`v1.31.0`) |
|---|---|---|
| Total `src/` Clojure namespaces | 187 | **182** |
| Orphan namespaces (`0` prod & `0` test refs) | 0 | **0** |
| Test-only `src/` namespaces | 10 | **1** (`bb-agent.state-hygiene` contract gate) |
| Dead private Clojure vars | 0 | **0** |
| Dead public Clojure vars (`0` callers anywhere) | 29 | **0** |
| Dead Web JS functions (`0` callers anywhere) | 3 | **0** |
| Over-exported Web JS internal helpers | 7 | **0** |
| `.bak*` fossils in `scripts/` | 2 | **0** |
