# ADR 0288 — Self-Heal Nudge on Phantom XML/DSML Tool Markup & Honest Exhaustion Message (`v2.86.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.86.0`

## Context

When a single-provider session (no `:provider/fallbacks`) emitted a one-off `<｜DSML｜ calls>` pseudo-tool block mid-turn, `src/bb_agent/core.clj` had no self-heal nudge before halting: `promote-next-fallback` returned `nil`, immediately terminating the turn and calling `loop-break/chain-exhausted-message` with `r-tool = nil` and `pending = ""`, which rendered the broken message `"⚠️ Loop guard: `` repeated 3x with identical arguments; dropped call: ."`.

## Decision

1. In `src/bb_agent/core.clj`, when `:phantom-xml` fires with no fallback provider and `truncation-nudges < 2`, inject a corrective system nudge instructing the model to re-emit via structured `tool_calls` instead of killing the turn on strike 1.
2. In `src/bb_agent/loop_break.clj`, harden `chain-exhausted-message` so nil/blank `tool-name` emits an honest phantom-XML/DSML exhaustion message and never renders empty backticks or an empty `dropped call:` clause.
