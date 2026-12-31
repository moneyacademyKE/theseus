# ADR 0333 — KV-Cache Prefix Stability Across Mid-Turn Promotion & Long-Turn Telegram Flow Pacing (`v2.145.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.145.0`)
- **Context:** Forensic analysis of 95 recent Telegram turns (`median 648.5s / 10.8m`, `p90 1,399.4s / 23.3m`, `max 4,934.7s / 82.2m`) showed that individual tools execute in `1–83 ms`, but `87/95` (`91.6%`) of turns suffered a mid-turn KV-cache prefix shift when Round-3 `:codemode` auto-promotion shrank `provider/tools` from `41` → `3` and injected `cm-block` and `pressure-nudge` as `{:role :system}` messages — producing `67,868` median / `128,760` max uncached input tokens. Concurrently, `telegram-poll.log` recorded `frame=111` (100+ `editMessageText` calls in one turn) alongside `telegram flow upsert failed: request timed out`.

## Decision

1. **Immutable tool-schema prefix on mid-turn auto-promotion (`src/bb_agent/core.clj`):** Keep `round-tools` equal to `active-tools` when `:codemode` auto-promotes mid-turn, only recomputing `(tools/active-definitions round-cfg)` when `(seq discovered-tools)` or opt-in `(:tools/shrink-on-promote? round-cfg)` is true. Enforcement (`:turn/auto-hybrid?`, `:codemode/auto-promoted`, blocked-tool nudges) remains intact without invalidating the provider KV cache.
2. **Trailing `{:role :user}` mid-turn nudges (`src/bb_agent/core.clj`):** Emit `cm-block` and `pressure-nudge` as trailing `{:role :user}` messages instead of `{:role :system}`, and record `:cache/prefix-changes` on text-only final `turn*` exits.
3. **Long-turn Flow Card pacing (`src/bb_agent/telegram_flow.clj`):** Extend `async-edit-interval-ms` with two high-frame rungs (`<= 10 -> 400ms`, `<= 30 -> 800ms`, `<= 45 -> 1500ms`, `<= 60 -> 2500ms`, `> 60 -> 4000ms`), reducing Telegram Bot API edit pressure on long turns by `2.67×` without slowing short turns.

## Verification

- 7 suites (`kv-cache-prefix-stability-test`, `telegram-speed-pacing-test`, `autonomous-modes-parallel-delight-test`, `reliability-sla-test`, `round-budget-cliff-test`, `telegram-flow-test`, `core-test`): `Ran 75 tests containing 370 assertions. 0 failures, 0 errors.`
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `428/428` (`never-run: 0`, `ghost: 0`).
- `bb certify`: `100/100 (Grade A+)`.
