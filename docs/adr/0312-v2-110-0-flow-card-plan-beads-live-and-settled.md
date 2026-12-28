# ADR 0312 — Restore Live & Settled Plan Beads on Telegram Flow Cards (`v2.110.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Telegram Flow Cards stopped showing visual plan progress beads (`▰▰▱▱▱ 2/5`) in three places:

1. `telegram_flow_render/render-flow` gated `beat-hdr` on `(and (not settled) (or archetype archetype-label pill (>= n 2)))`, omitting plan beads on Tool Call #1 (`n = 1`) when no archetype/pill was set.
2. When a Flow Card settled (`settled` truthy), `beat-hdr` was suppressed and the settled footer omitted the plan beads bar entirely.
3. `telegram_flow/flow-emit` handled `:plan/update` by updating `@flow :plan` and upserting the separate Plan Card, without refreshing an already-live Flow Card message (`(:msg-id @flow)`).

## Decision

1. Extract `telegram_delight/plan-beads-bar` (`▰▰▱▱▱ done/total`) as a reusable pure helper.
2. Include `plan-bar` in `render-flow`'s `beat-hdr` condition (live on `n = 1`+) AND in the settled Flow Card footer (`extras` for multi-tool cards, `📋 <bar>` for single-tool cards).
3. In `telegram_flow/flow-emit` `:plan/update`, call `(upsert! flow ...)` whenever `(:msg-id @flow)` is already live so plan bead progress updates in-place immediately.

## Verification

- `bb-agent.telegram-flow-test` + `bb-agent.telegram-delight-test` → `27` tests, `122` assertions, `0` failures, `0` errors.
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
