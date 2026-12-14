# ADR 0145: Telegram Anti-Boredom Engine — Narrative Beats, Live Steering, Streaming, Next-Move Chips, Reactions & Visual Media (`v1.136.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.136.0`
- **Owner:** Moe

## Context

Waiting on 30s–3min agent turns in Telegram previously showed a static debugger log (`⚙️ Working • 7 tool calls • 45s`) and ended on an empty input box. Meanwhile, the configured `:openai-compatible` provider (`api.inferhub.dev/v1`) already exposes modern image generation models (`oai/gpt-image-2.6-sunburst`, `alitp/qwen-image-3.0-pro`, `mm/MiniMax-H3-Image-Highspeed`, etc.), and Telegram Bot API natively supports `sendAnimation` (GIFs), `sendSticker`, `setMessageReaction`, and `inline_keyboard` callbacks.

## Rich Hickey Gap Analysis

| Capability | Before | After (`v1.136.0`) | Utility | Complexity | Trade-off |
|---|---|---|---|---|---|
| Narrative Beat + Archetype Badge | Raw `✅ read_file ×4` log | Eileen phase beat + archetype badge + `▰▰▰▱▱` bar above folded log | Very High | Low | Zero extra LLM calls; deterministic beat mapping |
| Live Mid-Turn Steering Buttons | Passive wait until turn ends | `[⚡ CodeMode]` `[🧠 Escalate]` `[🛑 Stop]` inline buttons wired to `:turn/drain-steer` | Very High | Low | Drops keyboard on settle so stale buttons can't be clicked |
| Streaming First-Thought Preview | Silence until full synthesis ends | Throttled (~1.2s) `:text/delta` preview edited in place on flow card | High | Low | Throttled to respect Telegram edit rate limits |
| 1-Tap Next-Move Chips | Dead blank input box after reply | Context-aware follow-up buttons (`Run tests`, `Audit siblings`, `Next ready Bead`) | Very High | Low | Max 3 compact chips; fires real follow-up turn on tap |
| Live Reaction Choreography | One-shot static `👌` ack | Phase-driven emoji transitions (`👀` → `⚡` → `🧪` → `🔥`) deduplicated per message | High | Very Low | Fire-and-forget; never blocks turns |
| GIFs, Stickers & `generate_image` | Photos/documents only; no image gen | `sendAnimation`, `sendSticker`, `bb-agent.image-gen` (`oai/gpt-image-2.6-sunburst` default) + `generate_image` & `telegram_media` tools | High | Medium | Fail-open; rate-limited celebration; injectable transport for offline TDD |
| Curiosity Teasers | None | Rate-limited daily ready-bead / win-ledger teaser with `[👀 Show me]` `[⏭️ Snooze]` | Medium | Low | Strictly opt-in / 24h cooldown so it never spams |

## Decision

Implement the complete anti-boredom stack across two clean, cohesive modules (`bb-agent.telegram-delight` and `bb-agent.image-gen`) wired into `telegram_flow.clj`, `telegram_upload.clj`, `telegram_intake.clj`, `telegram_lifecycle.clj`, `tools.clj`, and `tool.clj`, with zero new dependencies, full Red/Green TDD (`test/bb_agent/telegram_delight_test.clj`), and 2 new deterministic chaos probes (**226/226 probes**).

## Consequences

- Every turn feels alive from second 1 (reaction choreography, archetype badge, narrative beat, live streaming preview, tactile steering buttons) and maintains momentum on completion (1-tap Next-Move Chips).
- Eileen can generate custom images via configured provider models and send Telegram GIFs/stickers natively.
- All delight/media paths are fail-open and zero-blocking.
