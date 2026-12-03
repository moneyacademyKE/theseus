# ADR 0030: Multi-Mode Agent Personas & Role-Based Model Router (`v1.14.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

One-size-fits-all tool access and model selection either waste expensive frontier reasoning tokens on trivial Q&A or allow read-only analysis turns to mutate files unsafely.

## Decision

Add `src/bb_agent/modes.clj` (zero new dependencies) + `/modes` + `/mode <name>` + `GET /api/modes` + `POST /api/mode`:
- 7 built-in modes (`:architect`, `:code`, `:debug`, `:review`, `:research`, `:ask`, `:ops`) plus `<home>/modes.edn` custom overrides and per-session file-locked persistence.
- Read-only tool fencing (`tool-allowed?`, `filter-tools-for-mode`), concise overlays, reasoning-effort hints, max-round caps, and next-mode handoff suggestions.
- Complexity/budget/circuit-breaker/vision-aware `route-model` + `apply-mode-to-cfg`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 176/176 suites named & required, 0 never-run.
- `bb-agent.modes-test`: 3 tests, 22 assertions, 0 failures, 0 errors.
- `bb test:fast`: exit 0 (`23/23` Node web tests, goal tests, web module graph).
