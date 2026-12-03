# ADR 0043: Swarm Blackboard, TTL File-Claim Leases & Verified Handoffs (`v1.27.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Parallel coding workers collide silently on shared files, stall indefinitely when a crashed worker leaves an unexpiring lock behind, and drop state across context handoffs when files mutate in between.

## Decision

1. **Atomic CAS Shared Blackboard (`src/bb_agent/blackboard.clj`):**
   - `cas-put!` enforces monotonic `:version` compare-and-swap under `aio/with-file-lock` (`state/blackboard.edn`), returning `:version-conflict` on stale writers.
2. **Auto-Expiring Resource Leases & Deadlock Detection:**
   - `acquire-lease!` / `renew-lease!` / `release-lease!` / `sweep-expired-leases!` support `:exclusive` and `:shared` modes with explicit `:ttl-ms` so dead workers never wedge the swarm.
   - `detect-wait-cycles` detects circular waiter->holder deadlocks.
3. **SHA-256 Verified Handoffs & Agent Mail:**
   - `create-handoff!` hashes target files on disk; `accept-handoff!` re-hashes and rejects any drifted file list before execution.
   - Added `post-mail!`, `poll-mail`, `ack-mail!`, CLI `bb blackboard`, `/swarm-status` command, and `GET/POST /api/blackboard`.

## Verification

- Red/Green TDD (`bb-agent.blackboard-test`): 3 tests, 21 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/blackboard.clj test/bb_agent/blackboard_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 188/188, 0 never-run.
