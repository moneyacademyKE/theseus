# ADR 0253: Nested Session Result Capping, Parallel Turn Startup, Stale-Plan Auto-Archive, & Workflow Delimiter Pre-Check (`v2.51.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.51.0`

## Context

Empirical inspection of live `state/sessions/telegram-*.edn` files showed 6 active chats sitting at **7.3–9.4 MB** for only 25 turns (`272.8ms` parse per turn). Byte breakdown revealed **91.2% (`8.57 MB`)** was unbounded nested maps/vectors in `:tool/results` (because `session/cap-tool-results` only capped top-level `string?` fields, skipping `run_workflow` `:result` maps and `read_file` `:files` vectors). Meanwhile, `core/run-turn!` ran 5 independent read-only startup loaders sequentially, 3 stale active plans (>48h) lingered in `state/plans/`, and unbalanced `run_workflow` scripts produced generic SCI reader errors.

## Decision

1. **Cap nested collections in `session/cap-tool-results` (`src/bb_agent/session.clj`):** Any `(coll? v)` whose `pr-str` exceeds `tool-result-field-cap` is losslessly spilled to disk via `cap-persisted-str` and stored as `{:truncated? true :preview ...}`.
2. **Parallel turn-startup context loading + `:turn/startup-ms` telemetry (`src/bb_agent/core.clj`, `src/bb_agent/stats.clj`):** Runs `memory/attach-memories`, `semantic-memory/attach-context`, `brain/load-brain-context`, `skill/skills-summary`, and `prefetch/prefetch-block` concurrently via `future`, records `:turn/startup-ms`, and reports median startup ms in `bb stats:speed`.
3. **Stale active-plan auto-archive (`src/bb_agent/self_heal.clj`):** `archive-stale-plans!` archives `:active` plans untouched for `> 48h` (archived 3 live stale plans on cutover).
4. **O(n) Delimiter Pre-Check (`src/bb_agent/workflow_helpers.clj`, `src/bb_agent/workflow.clj`):** `check-delimiters` validates `()`, `[]`, `{}` (ignoring strings and line comments) before `sci/eval-string*`, emitting pinpoint line/col mismatch errors.
5. **Session bloat check in `bb doctor` (`src/bb_agent/doctor.clj`):** Warns (`:warning`) when any hot session file exceeds `5 MB`.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `15/15` checks clean (`exit=0`)
- `progress-guard-test` + `core-test` + `workflow-test` + `self-heal-test`: `56 tests, 234 assertions, 0 failures, 0 errors` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, all 6 gates PASS (`exit=0`)
