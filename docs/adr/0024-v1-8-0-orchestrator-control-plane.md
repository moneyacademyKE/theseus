# ADR 0024: Autonomous Orchestrator Control Plane (`v1.8.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

`bb-agent.orchestrator` shipped as a CLI-only engine (`bb orchestrate`), with no way to launch, inspect, resume, or cancel autonomous 6-phase runs from Telegram or Web Deck, and `e2e.web-test` carried two failing assertions against the removed `/css/login.css`.

## Decision

1. **Control-Plane Primitives (`src/bb_agent/orchestrator.clj`):**
   - Added `list-runs` (poison-tolerant, newest-first), `recoverable-runs`, `request-stop!` / `cancel-requested?` (durable `.cancel` flag checked before every phase and stress round), `launch-async!` (detached background execution), and fault-isolated `:on-phase` / `:on-complete` callbacks.
   - Added `handle-command!` supporting `/orchestrate <goal> [--release]`, `status [run-id]`, `resume <run-id>`, and `stop <run-id>`.
2. **Channel & HTTP Integration:**
   - Wired `/orchestrate` into `telegram_intake.clj` (automatically shared with Web Deck's `web_turn.clj`), with Telegram completion notifications routed through `delivery/send-message!`.
   - Exposed `GET /api/orchestrator`, `POST /api/orchestrator/run`, `POST /api/orchestrator/resume`, and `POST /api/orchestrator/stop` in `web_routes.clj` + `web.clj` (owner-gated writes).
3. **Web Deck Login Dialog Fix:**
   - Restored explicit `color: var(--text);` on `#login` in `web/css/pinball.css` and updated `test/e2e/web_test.clj` to assert `/css/pinball.css`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb-agent.orchestrator-test`: 9 tests, 35 assertions, 0 failures, 0 errors.
- `e2e.web-test`: full green pass.
