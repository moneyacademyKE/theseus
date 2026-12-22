# ADR 0246: Turbo Code Mode — Inline SDK Cheat-Sheet, Pre-Aliased Stdlib, 8-Wide Batch Helpers, & Inner-Call Progress Tracking (`v2.45.0`)

- **Status:** Accepted
- **Date:** 2026-12-22
- **Release:** `v2.45.0`

## Context

Forensic trace of `telegram--1005900454733.edn` Turn 12 (*"enable image download"*) showed Code Mode taking 36 tool calls and 11+ minutes for a ~30-line change because of four concrete friction points:
1. `tools/codemode-prompt-block` omitted parameter signatures for core tools, forcing 2 full rounds of `(parallel [...] #(t/help %))` on 12 standard tools.
2. `workflow.clj`'s SCI sandbox exported `clojure.string`, `clojure.set`, `clojure.edn`, and `cheshire.core` without short aliases (`str`, `set`, `edn`, `json`), causing `Unable to resolve symbol: str/join` crashes.
3. The model wrapped 1-line reads/edits in separate `run_workflow` rounds instead of batching recon + edits + tests, and `default-max-concurrency` capped `parallel` at `4`.
4. `progress_guard.clj` only inspected top-level `:tool/name`, so edits/tests executed inside `run_workflow` did not reset the sliding 8-minute `:max-stagnant-ms` clock. Additionally, live `config.edn` ran `:reasoning-effort "max"` on every trivial tool round.

## Decision

1. **Turbo Code Mode prompt (`src/bb_agent/tools.clj`):** Inline compact signatures for the top 10 workhorse `t/*` functions, document `read-many`/`sh-many`/`str/*`/`json/*`/`edn/*`, and add an explicit Batch-First + Skip-Ceremony rule for small 1–3 file tasks.
2. **Faster `workflow.clj` SCI runtime (`src/bb_agent/workflow.clj`):**
   - Raise `default-max-concurrency` from `4` → `8`.
   - Pre-alias `str`, `set`, `edn`, and `json` in `sci/init` `:namespaces`.
   - Add instant batch helpers `read-many` and `sh-many` in `:bindings`.
   - Record `:workflow/inner-calls` (`[{:tool/name ... :tool/args ... :status ...}]`) on `run_workflow` results.
3. **Progress Guard inner-call visibility (`src/bb_agent/progress_guard.clj`):** Expand `:workflow/inner-calls` into `observe-round` pairs so edits, passing tests, plan advances, and deliveries inside `run_workflow` reset `:last-progress-ms` and edit-churn counters.
4. **Live config (`config.edn`):** Drop default `:reasoning-effort` from `"max"` → `"medium"` so each LLM round runs 2–4× faster.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `13/13 [OK]` (`exit=0`)
- `bb-agent.progress-guard-test` + `bb-agent.workflow-test`: `Ran 22 tests containing 88 assertions. 0 failures, 0 errors.` (`exit=0`)
- `bb chaos`: 277/278 passed (sole failure is unrelated uncommitted WIP in `src/bb_agent/eval_harness.clj` from an automated session).
