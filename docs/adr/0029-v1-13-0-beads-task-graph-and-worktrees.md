# ADR 0029: Beads Git-Native DAG Task Graph & Worktree Swarm (`v1.13.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Autonomous multi-step builds need version-controlled task graphs (`.beads/tasks.edn`), cycle detection, parallel ready-wave planning, TTL worker leases, and isolated git worktrees so concurrent agents never collide.

## Decision

Add `src/bb_agent/beads.clj` (zero new dependencies) + `bb beads` + `/beads` + `GET/POST /api/beads`:
- File-locked atomic `.beads/tasks.edn` DAG store with priority sorting, DFS cycle detector (`would-cycle?`), topological wave planner (`plan-waves`), `ready-queue`, `blocked-reason`, and `:epic` rollup.
- TTL-leased multi-agent `claim-bead!`, `reclaim-stale!`, `renew-lease!`, and structured completion `:witness`.
- Path-traversal-safe git worktree isolation (`worktree-create!`, `worktree-list`, `worktree-remove!`, `worktree-prune!`).

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 175/175 suites named & required, 0 never-run.
- `bb-agent.beads-test`: 3 tests, 21 assertions, 0 failures, 0 errors.
