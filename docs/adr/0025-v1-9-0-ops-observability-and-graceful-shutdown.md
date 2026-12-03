# ADR 0025: Production Observability, Outbox Dead-Letter Replay & Web Deck Graceful Shutdown (`v1.9.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

After shipping durable boot auto-resume (`v1.7.0`) and the autonomous orchestrator control plane (`v1.8.0`), three operational blind spots remained:
1. Dead-lettered outbox files in `state/outbox/dead/` had no inspection or atomic replay path.
2. Operators had no fast, local-only live runtime health command/endpoint combining version, outbox queues, pending turns, and active orchestrator runs.
3. `com.theseus.web` lacked a SIGTERM shutdown hook, so `launchctl kickstart -k` terminated in-flight web turns without draining `web-lanes` or flushing `state/web-lane.edn`.

## Decision

1. **Outbox Dead-Letter Inspection & Replay (`src/bb_agent/outbox.clj`):**
   - Added `dead-dir`, `dead-count`, `dead-letters`, and `replay-dead!` (resets `:attempts 0`, clears `:next-attempt/at`, moves valid records atomically back to pending, and leaves poison files in `dead/` for inspection).
2. **Unified Live Runtime Health (`src/bb_agent/doctor.clj`, `telegram_intake.clj`, `web_routes.clj`, `web.clj`):**
   - Added fast local-only `doctor/runtime-health` + `format-runtime-health`.
   - Exposed `/doctor` (alias `/health`) and `/outbox [replay]` across both Telegram and Web Deck, plus `GET /api/health` and owner-only `POST /api/outbox/replay`.
3. **Web Deck Graceful SIGTERM Shutdown (`src/bb_agent/web_turn.clj`, `src/bb_agent/web.clj`):**
   - Added `web-turn/drain-and-shutdown!` and wired `install-shutdown-hook!` (10s grace) in `web/-main`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 171/171 suites named & required, 0 never-run.
- `bb test:fast`: exit 0 (23/23 Node web tests, goal tests, web graph).
- `bb-agent.ops-observability-test` + `e2e.outbox-test` + `bb-agent.orchestrator-test` + `bb-agent.autoresume-async-test`: 31 tests, 137 assertions, 0 failures, 0 errors.
