# ADR 0252: Thirteen Next-Wave Harness Improvements — Cache Purity, Transactional Code Mode, Deep CodeGraph, & Ops/Eval Hygiene (`v2.50.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.50.0`

## Decision

Shipped all 13 seam-grounded improvements across three cohesive waves (zero new `bb.edn` dependencies; extracted `src/bb_agent/workflow_helpers.clj` and `src/bb_agent/eval_promote.clj` to keep every touched file cleanly under the 500 LOC ceiling):

### Wave 1 — Speed & KV-Cache Purity (`2a41132`)
1. **Hysteresis context pruning (`src/bb_agent/core.clj`):** Avoids mutating older messages on every round above `live-budget` (prevents repeated KV-cache invalidation).
2. **Prefix cache fingerprinting (`src/bb_agent/core.clj`, `src/bb_agent/stats.clj`):** SHA-256 hashes `(leading system messages + active tool schemas)` per round, records `:cache/prefix-changes`, and reports total shifts in `bb stats:speed`.
3. **Transactional `(edit-and-verify! edits dir)` (`src/bb_agent/workflow_helpers.clj`):** Snapshots target files, runs `edit-many` + `verify-changed!`, and automatically restores original bytes on scoped `clj-kondo` lint/parse errors.
4. **Per-key smart truncation (`compact-map-output` in `workflow_helpers.clj`):** Keeps every key visible in oversized workflow maps instead of tail-chopping trailing keys.
5. **Hoisted static SCI maps + async boot CodeGraph warm (`workflow_helpers.clj`, `telegram_lifecycle.clj`):** Eliminates per-call SCI stdlib map allocation and warms `code-graph/index` asynchronously at daemon boot.

### Wave 2 — Deep CodeGraph & Provider Speed (`83cee89`)
6. **`(read-with-callers path sym dir)` (`workflow_helpers.clj`):** Fetches target Clojure form + CodeGraph callers in 1 parallel call.
7. **Live architectural drift inside `(verify-changed!)` (`workflow_helpers.clj`):** Surfaces `graph_changes` `:architecture` drift directly in the 2s edit-verify loop.
8. **CodeGraph-populated `:verify-all-cmd` in Plan Engine v2 (`src/bb_agent/plan.clj`):** `suggest-verify-cmd` + automatic population when `:may-touch` and `:cwd` are supplied without an explicit `:verify-all-cmd`.
9. **Provider-gated `prompt_cache_key` (`src/bb_agent/provider.clj`):** Attaches `:prompt_cache_key "theseus:<session-id>"` on streaming & non-streaming OpenAI-compatible payloads when `:prompt-cache-key? true`.
10. **In-process `(run-ns-tests ns-names)` (`workflow_helpers.clj`):** ~40ms in-process `clojure.test/run-tests` path recording directly into `:workflow/inner-calls`.

### Wave 3 — Ops, Taste, & Eval Hygiene (`v2.50.0`)
11. **`bb eval from-session <session-id> <turn-idx>` (`src/bb_agent/eval_promote.clj`, `eval_harness.clj`):** Promotes any Telegram/CLI turn into a redacted `eval_harness` trajectory fixture.
12. **Social-video terminal-job archive & prune (`src/bb_agent/self_heal.clj`):** `prune-terminal-social-jobs!` archives excess `:sent`/`:failed` rows into `state/social-video/jobs-archive.edn` (archived `411` live historical rows, keeping `148`).
13. **`bb taste lint` (`src/bb_agent/taste_recall.clj`, `taste.clj`):** Flags duplicate normalized rules and 30d+ zero-hit stale rules so the static taste prompt stays lean.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `14/14 [OK]` (`exit=0`)
- `bb-agent.progress-guard-test` + `taste-test` + `self-heal-test` + `eval-harness-test`: `45 tests, 412 assertions, 0 failures, 0 errors` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, all 6 gates PASS (`exit=0`)
