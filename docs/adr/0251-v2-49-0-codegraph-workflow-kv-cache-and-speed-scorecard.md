# ADR 0251: CodeGraph in Code Mode (`verify-changed!`), Static Prefix KV-Cache Pinning, Turn Speed Scorecard, & Social-Video Doctor Check (`v2.49.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.49.0`
- **Related:** ADR 0247 (`v2.46.0`), ADR 0248 (`v2.47.0`), ADR 0249 (`v2.48.0`)

## Context

`v2.45`–`v2.48` established four strong pillars (Turbo Code Mode, Native CodeGraph, Externalized Social-Video, and Adaptive Reasoning Effort), but four seams between them remained unclosed:
1. `workflow.clj` had no CodeGraph bindings (`graph-impact`, `affected-tests`, `lint-changed`, `verify-changed!`), and `codemode-prompt-block` still advised skipping `repo_map`.
2. `core.clj` appended `cm-block` at the tail of `messages` every round (preventing prefix KV-cache reuse) and injected `pf-block` only on Round 0 (mutating the message prefix on Round 1).
3. Full `bb lint` (~4.5s across 305+ files) slowed inner edit-verify loops compared to scoped `clj-kondo --lint <changed>` (~150ms).
4. There was no one-command turn-speed scorecard (`bb stats:speed`) or unified social-video health check in `bb doctor`.

## Decision

1. **CodeGraph + Sub-2s Verification inside `workflow.clj` & `tools.clj`:**
   - Added `(graph-impact sym dir)`, `(affected-tests dir)`, `(lint-changed dir)` (~150ms scoped `clj-kondo`), and `(verify-changed! dir)` (parallel scoped lint + CodeGraph-ranked affected `clojure.test/run-tests`) to `workflow.clj`'s SCI bindings and `codemode-prompt-block`.
2. **Static Prefix KV-Cache Pinning (`src/bb_agent/core.clj`):**
   - Pinned `init-cm-block` and `init-pf-block` into the immutable Round-1 `messages` prefix so the prefix stays byte-identical across all rounds (only appending `cm-block` dynamically if `:tools/mode` promotes mid-turn).
3. **Turn Speed Scorecard (`src/bb_agent/stats.clj`, `bb.edn`):**
   - Added `stats/speed-summary`, `stats/print-speed-summary!`, and `bb stats:speed` reporting median/p90 tool calls per turn, error %, `run_workflow` adoption, and timeout/progress-guard halts across recent Telegram sessions.
4. **Unified Social-Video Health Check (`src/bb_agent/doctor.clj`):**
   - Added fail-soft `check-social-video-health` to `doctor/run-checks` summarizing TikTok/creators, IG seen count, and pending/failed job counts.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `14/14 [OK]` including `:social-video` (`exit=0`)
- `bb stats:speed`: verified live over `311` turns / `10` Telegram sessions (`exit=0`)
- `progress-guard-test` + `core-test` + `workflow-test` + `e2e.doctor-test` + `e2e.stats-test`: `Ran 61 tests containing 238 assertions. 0 failures, 0 errors.` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, `Certified: YES` (`exit=0`)
