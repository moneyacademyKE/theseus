# ADR 0023: Moe's 6-Phase Autonomous Operator Orchestrator

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Across live sessions, the owner repeatedly steered Theseus through the same high-rigor 6-stage loop:
1. Rich Hickey Gap Analysis (benchmarked against OpenCrabs, grounded in fresh file reads + web search)
2. Red/Green TDD Implementation (Babashka-only, zero new deps)
3. Adversarial Dogfood & Stress Testing (*"keep dogfood"*, *"stress test till you find several things"*, *"find 17 more things"*)
4. Second-Pass Polish (*"polish further"*)
5. Repo Hygiene & Absorb-After-Verify (*"clean up"*, `AGENTS.md` Rule 2)
6. Release & Live Deploy Ceremony (*"cut release"*, `AGENTS.md` Rule 12)

Manual prompting at each phase boundary is unnecessary once the loop, gates, and safety caps are encoded as data.

## Decision

Add `src/bb_agent/orchestrator.clj` (zero new dependencies) + `bb orchestrate` in `bb.edn`:
- **Data-driven 6-phase state machine:** `[:gap-analysis :implement :dogfood-stress :polish :cleanup :release]`.
- **Bounded adversarial stress loop:** `stress-scout` → `stress-fixer` iterates until `FINDINGS: 0` or `:max-stress-rounds` (default `2`).
- **Mechanical verification gate:** runs `bb lint` after mutating phases, triggers one bounded `gate-healer` pass on failure, and halts cleanly with `:status :gate-failed` if still red.
- **Durable phase checkpoints:** atomically persisted to `<home>/state/orchestrator/<run-id>.edn` after every phase; `bb orchestrate resume <run-id>` skips completed phases.
- **Safe release default:** `:release` is skipped unless `--release` / `:release? true` is explicitly passed.
- **Code Mode bridge:** `bb orchestrate script "<goal>"` emits a ready-to-run Clojure script for Theseus's native `run_workflow` tool.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 170/170 suites named & required, 0 never-run.
- `bb-agent.orchestrator-test`: 5 tests, 24 assertions, 0 failures, 0 errors.
