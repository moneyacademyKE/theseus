# ADR 0243: End-to-End Turn Deadline Propagation, Mid-Round Short-Circuit, & Shell Timeout Clamping (`v2.42.0`)

- **Status:** Accepted
- **Date:** 2026-12-21
- **Release:** `v2.42.0`
- **Related:** ADR 0242 (`v2.41.0` Progress Guard & `:max-turn-ms`)

## Context

An empirical audit of `v2.41.0`'s `:max-turn-ms` wall-clock deadline against live `bb doctor`, execution seams, and 124 recent Telegram turns surfaced four gaps:

1. **Live `bb doctor` error:** `:max-turn-ms` was omitted from `known-config-keys` in `src/bb_agent/doctor.clj`, causing `bb doctor` to fail `[ERROR] :config-keys` on live `v2.41.0`.
2. **Child execution bypassed parent deadline:** `turn-deadline-ms` lived only as a local `let` inside `core/run-turn!` and was checked only at the top of the outer loop. `run_workflow` (which already honors `:turn/cancelled?`) never saw deadline expiry, and `subagent/run-subagent!` passed `:max-turn-ms` straight through so a child spawned at minute 14:50 received a fresh 15-minute clock.
3. **Mid-round & in-flight overshoot:** Sequential tool bursts in `core.clj`'s `reduce` ran all emitted tools before re-checking `turn-deadline-ms`, and foreground `shell` / `bb_eval` calls were not clamped to the remaining deadline budget.
4. **`:max-tool-rounds 120` clipped healthy long-horizon turns:** Across 124 sampled Telegram turns, `23/124` (`18.5%`) legitimately used `100–380` tools with `3–9%` error rates.

## Decision

1. **Register `:max-turn-ms` in `doctor.clj` `known-config-keys`** so `bb doctor` validates the key cleanly.
2. **Propagate `:turn/deadline-ms` and compose `:turn/cancelled?` on `round-cfg` (`src/bb_agent/core.clj`):**
   - `run-turn!` takes `(min own-deadline-ms parent-deadline-ms)` when an incoming `:turn/deadline-ms` is present.
   - `round-cfg` attaches `:turn/deadline-ms` and a composed `:turn/cancelled?` predicate `(or (turn-cancelled? active-cfg) (deadline-expired?))`, automatically propagating wall-clock expiry into `run_workflow` and any cancel-aware tool without conflating deadline expiry with user cancellation in `active-cfg`.
   - Replaced empty `(catch Exception _ nil)` blocks on deadline/progress-guard synthesis with `recovered/report!`.
3. **Short-circuit sequential tools mid-round (`src/bb_agent/core.clj`):**
   - Before each sequential tool in `reduce`, check `(or (turn-cancelled? active-cfg) (deadline-expired?))` and emit a structured `:cancelled? true :executed? false` tool result so message history remains schema-valid for graceful synthesis.
4. **Clamp child subagents (`src/bb_agent/subagent.clj`) and foreground `shell`/`bb_eval` (`src/bb_agent/tool.clj`):**
   - `subagent/run-subagent!` inherits `:turn/deadline-ms` and clamps child `:max-turn-ms` to `(max 1000 (- parent-deadline-ms now))`.
   - `tool/handle-tool-request` clamps foreground `shell` and `bb_eval` `:timeout-ms` to `(min requested-ms remaining-ms)` (1s floor).
5. **Calibrate live `config.edn`:** Raise `:max-tool-rounds` `120` → `200`, relying on `Progress Guard` + end-to-end `:max-turn-ms` (`900000ms`) to halt thrashing without cutting off productive multi-file builds.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `13/13 [OK]` including `:config-keys` (`exit=0`)
- `bb-agent.progress-guard-test` + `e2e.subagent-test` + `e2e.doctor-test` + `bb-agent.workflow-test`: `Ran 37 tests containing 148 assertions. 0 failures, 0 errors.` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, `Certified: YES` (`exit=0`)
