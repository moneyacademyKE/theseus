# ADR 0144: Whimsy-First Chat & Mechanical `.md` Offload Backstop (`v1.135.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.135.0`
- **Owner:** Moe

## Context

Empirical audit of 33 recent live LLM replies in `/Users/moe/theseus/state/sessions/` showed **0% sycophancy / 0% emoji confetti** and **~79% active Eileen voice**, but **45% of replies (15/33) exceeded 1,400 chars** (up to 4,600 chars) and drifted into dry report prose after the opening paragraph. Prose alone ("chat is the compass, Markdown is the map") was not enough to keep long technical replies out of Telegram bubbles.

## Decision

1. **Doctrinal update (`brain/00-soul.md`):** Separated register by surface — Eileen in chat (≤ 8 lines / ~800 chars, dryly human even on refusals/bad news), seriousness in `.md` attachments.
2. **Mechanical `.md` offload backstop (`bb-agent.telegram-delivery`, `bb-agent.telegram-upload`, `bb-agent.telegram-intake`):**
   - `delivery/plan-md-offload` checks any outbound turn reply against `:md-offload-chars` (default `1800`; opt-out via `:md-offload? false`).
   - Replies exceeding the threshold are written to a private `<home>/state/reply-docs/reply-<uuid>.md` snapshot, then uploaded via `upload/send-file!` with the normal secret preflight and bounded delivery ladder. The **compass excerpt** replies to the confirmed document in the same chat and topic. Telegram holds the attachment and reply reference, so reopening it does not require the bot or its local file. Deleting the Telegram document removes that route; Theseus does not expose a second download endpoint.
   - Upload failures without a confirmed document fall back to inline HTML. A secret-preflight refusal does **not** fall back to inline output.
   - `/command` outputs stay inline (offload applies only to LLM turn replies via `run-telegram-turn!`).

## Consequences

- Telegram chat stays punchy and in Eileen's voice even when an LLM generates a 4,000-char audit.
- Full Markdown tables, diffs, and receipts remain lossless and readable as native `.md` documents.
- Group context (`gctx/record!`) still stores the full `:assistant/final` so follow-up turns never lose context.
