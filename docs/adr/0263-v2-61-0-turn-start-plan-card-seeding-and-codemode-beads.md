# ADR 0263: Turn-Start Active Plan Card Seeding & Code Mode Beads Visibility (`v2.61.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.61.0`)

## Context

In multi-turn Telegram sessions (`telegram--1004253270604-topic-652`), follow-up turns (`go`, `retry`) that ran `run_workflow` without calling `plan` never emitted `:plan/update` — leaving both the Telegram Plan Card unrefreshed and the Flow Card's `▰▱▱▱▱` progress bar empty. Meanwhile, under Round-1 `:tools/mode :codemode`, `t/beads` was absent from `codemode-prompt-block`'s inline cheat-sheet, causing multi-step turns to skip Beads.

## Decision

1. **Seed `:plan/update` & `:effort/active` at Turn Start (`src/bb_agent/core.clj`):** On every turn start, emit `:effort/active` (seeding the Flow Card's effort/mode pill from Round 1) and, when `plan/load-plan` (cached via `aio/read-edn-cached`) finds an `:active` plan for the session, emit `:plan/update` so the Plan Card and Flow Card progress bar stay live across follow-up turns.
2. **Expose `(t/beads ...)` in `codemode-prompt-block` (`src/bb_agent/workflow_helpers.clj`):** Document `(t/beads {:action "add|claim|complete|ready|board" ...})` alongside `(t/plan ...)` for multi-step repo work.

## Consequences

- Follow-up turns on active plans always hydrate the live Plan Card and Flow Card progress bar with ~0ms overhead.
- Code Mode turns see `t/beads` inline without burning a `discover_tools` or `t/help` round.
