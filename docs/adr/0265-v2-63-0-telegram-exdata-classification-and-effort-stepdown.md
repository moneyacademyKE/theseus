# ADR 0265: Telegram `ex-data` Error Classification & Reasoning-Stall Effort Step-Down (`v2.63.0`)

- **Date:** 2026-12-26
- **Status:** Accepted & Verified (`v2.63.0`)

## Context

Overnight logs from `telegram--1004253270604-topic-652` surfaced two class-of-defect bugs:
1. **`classify-telegram-error` missed `telegram_delivery/deliver-failure` `ex-data`:** `deliver-failure` puts the actual Telegram API description in `:failure/description` (and `:failure/retry-after` / `:failure/status`) while setting `(.getMessage e)` to `"Telegram delivery failed: terminal"`. As a result, benign `message is not modified` and deleted-card `message to edit not found` errors were misclassified as `:transient`, logging opaque Plan Card failures and tripping 5s backoff.
2. **Per-provider `:reasoning-effort "max"` ignored explicit overrides & retried reasoning-only stalls at `"max"`:** `provider-config-for` only applied `(:reasoning-effort cfg)` when `(nil? (:reasoning-effort pcfg))`, causing compaction/closing-summary `"low"` overrides to be ignored and causing `"go"` to stall 2 rounds in a row at `"max"`.

## Decision

1. **Inspect `ex-data` in `classify-telegram-error` (`telegram_flow.clj`):** Combine `(.getMessage e)` + `(:failure/description data)`, check `(:failure/retry-after data)` & `(:failure/status data)`, and include `(:failure/description data)` in error logs.
2. **Add `:reasoning-effort/override` & `step-down-reasoning-effort` (`core.clj`):** Let explicit overrides (`:reasoning-effort/override`) take precedence over per-provider defaults for background compaction, closing-summary retries, and reasoning-only stall retries (`"max" → "medium" → "low"`).

## Consequences

- Plan Card and Flow Card no-op/deleted-message errors classify accurately with zero false backoffs.
- Providers pinned to `"max"` reasoning automatically recover from reasoning-only stalls on the very next retry without burning the turn.
