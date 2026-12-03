# ADR 0045: Self-Healing Doctor Auto-Repair, 30-Probe Chaos Suite & Certification v2 (`v1.29.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Unattended overnight agent daemons accumulate transient scars: truncated `.edn` files after sudden SIGKILL, expired worker leases left behind in `blackboard.edn`, orphaned `.lock` files, or missing state subdirectories. Diagnosis alone leaves operators manually SSHing in to sweep stale files.

## Decision

1. **Dry-Run-by-Default Transactional Auto-Repair (`src/bb_agent/self_heal.clj`):**
   - `diagnose` inspects all known runtime state schemas, lock mtimes, missing runtime directories, expired Blackboard leases, and dead-letter outbox depth without disk mutation.
   - `heal!` defaults to `:apply? false`; when `:apply? true` / `--apply`, quarantines corrupt `.edn` files to `.corrupt-<ts>.bak` before restoring valid empty schemas, sweeps expired Blackboard leases, cleans stale `.lock` files older than threshold while keeping fresh locks, ensures runtime subdirectories exist, and optionally replays dead letters.
2. **30-Probe Chaos Suite & Certification v2 (`chaos_harness.clj`, `certification.clj`):**
   - Expanded `bb chaos` from 15 to 30 deterministic fault-injection & adversarial probes organized cleanly into 6 `<60`-line probe groups covering every subsystem from `v1.10.0` through `v1.29.0`.
   - Upgraded `bb certify` (`certification.clj`) to audit all 20 new Clojure & Web modules (`core-new-modules`) plus `scripts/check_web_graph.bb` (`:web-graph`).
3. **CLI, Chat & HTTP API Wiring:**
   - Added `bb heal [--apply]`, `/heal [apply]` across Telegram/Web chat commands, and owner-only `POST /api/heal` (`web_routes.clj`, `web.clj`).

## Verification

- Red/Green TDD (`bb-agent.self-heal-test` + `bb-agent.chaos-certification-test`): 4 tests, 24 assertions, 0 failures, 0 errors.
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 189/189, 0 never-run.
- `bb chaos`: 30/30 probes passed.
- `bb certify`: 100/100 (Grade A+), Certified: YES.
- `bb test:fast`: exited 0 (`25/25` Node web tests).
