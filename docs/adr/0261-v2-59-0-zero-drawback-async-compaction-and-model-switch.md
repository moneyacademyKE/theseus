# ADR 0261: Zero-Drawback Background Compaction & `/model` Provider Switching (`v2.59.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.59.0`)

## Context

Forensic inspection of `telegram--1004253270604-topic-652` (53 turns) uncovered two production bugs:
1. **15.2s–99.3s pre-LLM startup stalls:** While all 6 local loaders took 86ms total, `core/history-messages` → `compression/compress-session-turns!` called the heavy primary reasoning model synchronously on every 1-turn delta, stalling the user and busting the KV-cache prefix on every turn.
2. **`/model opencrabs / combo` provider-switch bug:** `telegram_intake.clj` persisted `:model "opencrabs / combo"` without trimming spaces around `/` or switching `:provider` to `:opencrabs`, leaving turns pinned on `:infered-local`.

## Decision

1. **Zero-Drawback Async + Hysteresis + Low-Effort Compaction (`compression.clj`, `core.clj`):**
   - Defer compaction off the hot path when unsummarized turns fit inside `1.5×` history budget (`:async? true`, `:max-unsummarized-chars`), returning `[checkpoint] + delta + tail` immediately (0ms user stall, 0 dropped turns).
   - Batch background compactions with `:min-delta-turns 4` (serialized per `session-id` via `in-flight-compactions`) so the KV-cache prefix stays pinned across 4 turns.
   - Run summarizer calls with `:reasoning-effort "low"` (~3s vs. 30–99s), and fall back to synchronous compaction automatically if unsummarized turns ever exceed `1.5×` budget.
2. **`/model` Provider & Whitespace Normalization (`telegram_intake.clj`):**
   - Strip spaces around `/` (`"opencrabs / combo"` → `"opencrabs/combo"`).
   - When the prefix matches a configured key in `(:providers cfg)`, switch both `:provider` and `:model` in `config.edn` and update any per-session metadata override.

## Consequences

- Startup latency on 50+ turn chats drops from **15–99s → <100ms** with zero amnesia and full context-overflow protection.
- `/model opencrabs / combo` reliably switches both provider and model.
