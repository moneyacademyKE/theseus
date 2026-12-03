# ADR 0040: Deterministic Trajectory Recorder, Offline Replay & Eval Harness (`v1.24.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

End-to-end LLM evaluations are flaky and slow if coupled to live inference. Frameworks like SWE-agent and UK AISI Inspect AI achieve deterministic agent TDD by recording tool trajectories cleanly, replaying tool interactions offline against stubs, and diffing golden baseline runs against candidates in CI.

## Decision

1. **Secret-Scrubbed `.traj.edn` Recorder (`src/bb_agent/eval_harness.clj`):**
   - `new-trajectory`, `record-step!`, `finalize-trajectory!`, `save-trajectory!`, `load-trajectory` scrub outputs & string args through `policy/scan-secrets` before disk persistence.
2. **Offline Stubbed Replay (`replay-trajectory`):**
   - Executes recorded tool steps against deterministic handler functions with zero LLM or network IO, surfacing exact step divergences.
3. **Declarative Assertion Suite & Regression Diff (`run-eval-suite`, `compare-runs`):**
   - Checks `:max-steps`, `:max-tokens`, `:max-ms`, `:required-tools`, `:forbidden-tools`, `:anti-slop-clean?`, and `:custom-pred`, computes `pass@1`, persists runs under `state/evals/runs/`, and flags newly failing cases + token-inflation regressions.
   - Wired `bb eval` CLI (`bb.edn`) and `GET /api/eval` (`web_routes.clj`, `web.clj`).

## Verification

- Red/Green TDD (`bb-agent.eval-harness-test`): 3 tests, 15 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/eval_harness.clj test/bb_agent/eval_harness_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 185/185, 0 never-run.
