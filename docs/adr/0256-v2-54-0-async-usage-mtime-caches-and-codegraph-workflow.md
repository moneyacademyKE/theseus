# ADR 0256: 13 More Significant Improvements — Async Usage Flush, Universal `(mtime, size)` Caches, Deep CodeGraph Primitives, & Adaptive Stream-Idle Timeouts (`v2.54.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.54.0`

## Decision

Shipped 13 high-leverage improvements across three pillars (zero new `bb.edn` dependencies; every touched file `<500 LOC`):

### Wave A — Hot-Path I/O & Zero-Wait Execution
1. **Non-blocking coalesced `usage/tool-event!` flush (`src/bb_agent/usage.clj`):** Buffers `:tool` events in memory (immediately visible to `load-events`) with a 250ms coalesced async flush + synchronous `flush-pending!` on `:turn` writes, eliminating synchronous 1.66 MB disk rewrites on every tool call.
2. **`(mtime, size)` cache on `memory/load-memories` (`src/bb_agent/memory.clj`):** Eliminates per-turn `memory.edn` disk re-parsing.
3. **`(mtime, size)` cache on `semantic-memory/load-summaries` (`src/bb_agent/semantic_memory.clj`):** Eliminates per-turn `session-summaries.edn` disk re-parsing.
4. **Bounded `(mtime, size)` cache on `session/load-turns` (`src/bb_agent/session.clj`):** 64-entry per-file cache making repeat turn/session reads instant.
5. **Tighter 2 MB hot-session compaction threshold (`src/bb_agent/self_heal.clj`, `src/bb_agent/doctor.clj`):** Lowered threshold `5 MB → 2 MB` and compacted 7 more live sessions.

### Wave B — Turbo Code Mode & CodeGraph Superpowers
6. **`(find-symbol sym dir)` (`src/bb_agent/workflow_helpers.clj`):** `<5ms` CodeGraph lookup inside `run_workflow`.
7. **`(call-path from to dir)` (`src/bb_agent/workflow_helpers.clj`):** 1-call multi-hop CodeGraph path tracing inside `run_workflow`.
8. **`(diff-summary dir)` (`src/bb_agent/workflow_helpers.clj`):** Parallel `git_diff --stat` + `graph-changes/analyze` pre-commit one-liner.
9. **Live workflow completion phase emission (`src/bb_agent/workflow.clj`):** Emits `:workflow/phase` with inner tool count and duration on completion.

### Wave C — Smart Resilience & Operator Velocity
10. **Effort-adaptive `stream-idle-timeout-ms` (`src/bb_agent/provider.clj`):** Scales stream-idle timeout by `:reasoning-effort` (`low` → 35s, `medium` → 60s, `high`/`max` → 120s; explicit `:stream-idle-timeout-ms` override preserved).
11. **`progress_guard` workflow verification credit (`src/bb_agent/progress_guard.clj`):** Directly credits passing `run_workflow` `:ok? true` verification maps (`:lint`/`:verify`).
12. **Doctor `:state-hygiene` check (`src/bb_agent/doctor.clj`):** Reports stale `.lock` files (>1h) and total archive disk footprint (`17/17` doctor checks).
13. **Unified `bb stats:all` ops dashboard (`src/bb_agent/stats.clj`, `bb.edn`):** One-screen summary combining usage, outbox, turn speed scorecard, and taste lint.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `17/17` checks clean (`exit=0`)
- `bb stats:all`: verified live (`exit=0`)
- `progress-guard-test` + `e2e.memory-test` + `e2e.semantic-memory-test` + `e2e.stats-test` + `e2e.doctor-test`: `48 tests, 234 assertions, 0 failures, 0 errors` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, all 6 gates PASS (`exit=0`)
