# ADR 0315 — Restore Direct `telegram_send_file` Advertisement in Telegram `:hybrid` Turns (`v2.113.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

When live deployments switched from `:tools/mode :classic` to `:tools/mode :hybrid`, `core-hybrid-tools` excluded `telegram_send_file`, hiding it behind `discover_tools`. As a result, agents inside Telegram topics stopped uploading generated `.md` reports and deliverables mid-turn.

## Decision

Add `"telegram_send_file"` to `tools/core-hybrid-tools` and note it in the `:hybrid` Turn-0 prompt block (`workflow_helpers.clj`). Because `tools/chat-unbound?` already strips `telegram_send_file` when no `:telegram/chat-id` / `:telegram/send-context` binding exists, headless CLI turns remain unaffected while live Telegram turns advertise `telegram_send_file` directly on Turn 0.

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.codemode-v2-test` + `bb-agent.tools-cli-channel-gate-test` → PASS (`0` failures, `0` errors).
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
