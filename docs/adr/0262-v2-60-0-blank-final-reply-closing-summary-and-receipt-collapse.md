# ADR 0262: Blank-Final-Reply Closing-Summary Retry & Collapsed Workflow Receipts (`v2.60.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.60.0`)

## Context

In `telegram--1004253270604-topic-652`, `opencrabs/combo` completed 12-call and 31-call `run_workflow` turns and then emitted an empty final assistant message. `core.clj` fell straight back to `turn-integrity/synthesize-silent-receipt`, which rendered 31 identical `- run_workflow — ok` lines with zero summary of what actually happened.

## Decision

1. **1-Shot Tool-Free Closing-Summary Retry (`src/bb_agent/core.clj`):** When a turn completes tools with an empty closing message (and turn deadline hasn't expired), run one tool-free `complete-chain` call at `:reasoning-effort "low"` asking for a concise factual summary of completed work, key paths, and blockers.
2. **Rich, Run-Length-Collapsed Receipts (`src/bb_agent/turn_integrity.clj`):** Enhance `format-tool-receipt` with `run_workflow` (`:description`), `edit_file`/`clj_edit`, `plan`, and `telegram_send_file` formatting, and collapse consecutive identical lines into `line (×N)` so even an emergency fallback stays readable.

## Consequences

- Multi-round `opencrabs/combo` turns finish with a real prose summary instead of a 31-line `- run_workflow — ok` wall.
- Zero new dependencies; `turn_integrity.clj` stays `<380 LOC`.
