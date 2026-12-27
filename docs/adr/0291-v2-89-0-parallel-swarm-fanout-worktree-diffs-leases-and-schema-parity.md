# ADR 0291 — Parallel Swarm Fan-Out, Untracked Worktree Diffs, Workspace Leases & Schema Parity (`v2.89.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.89.0`

## Context

Theseus could fan a swarm out but could not run it in parallel, and the seams that made that true were invisible in the tool contract:

1. **Fan-out was serial.** A turn that emitted several isolated `spawn_subagent` calls (`:read_only true`, a read-only `:role`, or `:worktree true`) ran them one after another, so a wave of N workers cost N sequential round-trips and the concurrency ceiling that existed on paper was never reached.
2. **Worktree diffs were incomplete.** `capture-worktree-diff` read `git status --short` but summarised only tracked modifications, so newly created untracked files (`??`) were invisible in the diff a worktree worker reported back, and rename lines (`R  old -> new`) and quoted paths were parsed unclearly.
3. **Leases never contended.** Non-worktree writers keyed their lease on `subagent:<id>:<cwd>`, which is unique by construction, so two workers in the same parent directory could each believe they held the workspace exclusively.
4. **The tool schema did not match runtime.** The `spawn_subagent` JSON schema omitted `read_only`, and the `max_rounds` description advertised `1-12, default 8` while the runtime allowed more.

## Decision

1. Add `subagent/parallel-safe?` in `src/bb_agent/subagent.clj` and extend the parallel execution seam in `src/bb_agent/core.clj`, so a turn's isolated `spawn_subagent` calls execute concurrently in bounded waves up to `:subagent/max-concurrent` instead of serializing one-by-one. `spawn_subagent` results are never cached as read-tool responses.
2. Raise the default concurrency ceiling: `default-max-concurrent` (`2` → `6`) in `src/bb_agent/subagent.clj`, so a real multi-worker wave is not refused for capacity before it starts.
3. Complete the worktree diff: `capture-worktree-diff` now includes bounded previews for newly created untracked files (`??`) and parses `git status --short` renames (`R  old -> new`) and quoted paths cleanly.
4. Give the lease a real contention surface: `subagent/lease-spec` in `src/bb_agent/subagent.clj` makes non-worktree writers contend on a shared `workspace:<parent-cwd>` exclusive lease (instead of the self-unique `subagent:<id>:<cwd>` key that never conflicted); read-only calls take a `:shared` lease, and worktree calls stay isolated.
5. Close the schema drift in `src/bb_agent/tools.clj`: expose `read_only` on the `spawn_subagent` JSON schema, and correct the `max_rounds` documentation (`1-12, default 8` → `1-36, default 24`) to match runtime behaviour.

## Verification

- `bb-agent.swarm-parallel-test` + `bb-agent.plan-and-subagent-test` + `bb-agent.v154-git-control-write-guard-and-subagent-bounds-test` → `13` tests, `97` assertions, `0` failures, `0` errors, including a 3-way `CountDownLatch` concurrency proof.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).
