# ADR 0250: Prompt-Aware Adaptive Reasoning Effort & Multi-Gear Escalation (`v2.48.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.48.0`
- **Related:** ADR 0247 (`v2.46.0` Round-1 Code Mode)

## Context

`v2.46.0` started every turn at `:reasoning-effort "low"` and promoted to `"high"` only after hitting a snag. While fast on routine prompts, starting hard architectural, debugging, concurrency, or security tasks at `"low"` risks picking a shallow Round-1 plan and wasting rounds before escalating.

## Decision

1. **Default live config stays `:reasoning-effort "medium"`** (strong Round-1 judgment while remaining ~2–3× faster than `"max"`).
2. **Add `adaptive-reasoning-effort` (`src/bb_agent/core.clj`):**
   - Preserves explicit `"max"` or `nil`.
   - Routes short trivial checks (`<60` chars starting with `ping`/`status`/`check`/`list`/`show`/`restart`/`version`/`health`) to `"low"`.
   - Routes hard problems (`>=300` chars or keywords like `architect`, `debug`, `diagnose`, `refactor`, `security`, `audit`, `race`, `deadlock`, `gap analysis`, `root cause`, `concurrency`, `migrate`, `performance`) directly to `"high"` from Round 1.
   - Keeps `"medium"` for standard implementation tasks.
3. **Add `escalate-reasoning-effort` (`src/bb_agent/core.clj`):**
   - Steps effort up one gear on `should-escalate?`: `"low"` → `"high"`, `"medium"` → `"high"`, `"high"` → `"max"`.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `13/13 [OK]` (`exit=0`)
- `bb-agent.progress-guard-test` + `bb-agent.core-test`: `Ran 33 tests containing 125 assertions. 0 failures, 0 errors.` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, `Certified: YES` (`exit=0`)
