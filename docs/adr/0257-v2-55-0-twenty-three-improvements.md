# ADR 0257: 23 Structural Improvements — Universal EDN Cache, Workflow Kit, Duration Telemetry, & Self-Heal Automation (`v2.55.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.55.0`

## Decision

Shipped 23 structural improvements across 4 waves (zero new `bb.edn` dependencies; extracted `src/bb_agent/workflow_kit.clj` so every touched file stays `<500 LOC`):

- **Wave 1 — Universal `(mtime, size)` EDN Cache (1–5, 23):** Added bounded `aio/read-edn-cached` + `aio/cache-stats` + `aio/invalidate-edn-cache!` in `src/bb_agent/atomic_io.clj` and wired it into `plan/load-plan`, `beads/load-store` (350 KB `.beads/tasks.edn`), `taste/load-store`, and `episodic/load-store`.
- **Wave 2 — Supercharged Workflow Kit (`src/bb_agent/workflow_kit.clj`, 6–13, 19):** Added `(changed-files dir)`, `(file-outline path)` (O(n) top-level symbol+line index), `(read-range path start end)`, `(test-file path)` (~40ms in-process runner), `(graph-context sym dir)`, `(graph-callees sym dir)`, `(search-and-read pat dir limit)` (1-call grep + parallel read), and `(check-syntax paths)` (`<2ms` batch delimiter check), all advertised in `codemode-prompt-block`.
- **Wave 3 — Resilience & Telemetry (`telegram_lifecycle.clj`, `core.clj`, `progress_guard.clj`, `stats.clj`, 14–18):** Flush `usage/flush-pending!` on daemon SIGTERM/shutdown, record `:turn/duration-ms` on every finished turn, surface median/p90 duration + `fallback/cooldown-status` + `aio/cache-stats` in `bb stats:speed` / `bb stats:all`, and ensure `progress_guard` does not credit rolled-back `edit-and-verify!` rounds as forward progress.
- **Wave 4 — Doctor & Self-Heal Automation (`doctor.clj`, `bb.edn`, 20–22):** Added `:codegraph-cache` and `:eval-trajectories` checks to `bb doctor` (`19/19` checks) and added one-command `bb doctor:fix` (`self-heal/heal! {:apply? true}` + `bb doctor`).

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `19/19` checks clean (`exit=0`)
- `bb stats:all`: verified live (`exit=0`)
- `bb-agent.progress-guard-test`: all tests green (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, all 6 gates PASS (`exit=0`)
