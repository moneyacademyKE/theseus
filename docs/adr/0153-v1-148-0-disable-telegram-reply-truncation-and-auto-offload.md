# ADR 0153 — Eliminate Telegram Reply Truncation & Auto-Offload (`v1.148.0`)

- **Date:** 2026-12-15
- **Status:** Accepted & Shipped (`v1.148.0`)
- **Supersedes:** ADR `0144` default auto-offload (`:md-offload? true` > 1,800 chars) and 8-line/800-char chat clipping rules

## Context

Owner directive: *"fix truncation on telegram replys. i hate truncation. find rules encouraging truncation and remove them."*

Two code paths and four brain rules were clipping or truncating Telegram replies:
1. `telegram_delivery/plan-md-offload` & `telegram_upload/deliver-turn-reply!` defaulted to `:md-offload? true`, chopping any reply over 1,800 chars down to a 650-char excerpt + `.md` attachment instead of delivering the full reply inline via `delivery/send-html!` (which already splits cleanly across 4096-char HTML-safe chunks).
2. `beads/handle-command!` hard-truncated `/beads` replies at 3,900 chars because `telegram_intake` sent slash-command replies via a single `delivery/send-message!` call.
3. Brain rules (`00-soul.md` lines 8–9, `20-owner.md`, `telegram-delivery.md`, `task-plane.md`) explicitly instructed Eileen to cap chat replies at `≤ 8 lines (~800 chars)` and offload bodies over 1,800 chars.

## Decision

1. **Full inline delivery by default (`bb-agent.telegram-delivery`, `bb-agent.telegram-upload`):** Changed default `:md-offload?` from `true` to **`false`** in both `plan-md-offload` and `deliver-turn-reply!`. Every Telegram turn reply now delivers 100% untruncated inline via `delivery/send-html!` (automatically split across 4096-char HTML-balanced messages). Explicit opt-in `{:md-offload? true}` remains supported.
2. **Untruncated slash-command replies (`bb-agent.beads`, `bb-agent.telegram-intake`):** Removed `truncate-reply` (`3900` char cap) from `beads/handle-command!`, and updated `telegram_intake` to split long slash-command replies across `tr/split-message` chunks.
3. **Removed truncation rules from brain files:** Scrubbed the `≤ 8 lines (~800 chars)` and `> 1,800 chars offload` directives from `00-soul.md`, `20-owner.md`, `telegram-delivery.md`, and `task-plane.md`.

## Verification Receipts

- Red/Green TDD (`telegram-md-offload-test` + `beads-test`): `13` tests / `110` assertions (`0` failures, `0` errors)
- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb certify`: **100/100 (Grade A+)**, Certified: YES, **220/220 chaos probes** (`exit=0`)
