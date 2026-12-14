# ADR 0147: Parallel Telegram-GIF Delight & Autonomous Hybrid CodeMode / Escalation (`v1.138.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.138.0`
- **Owner:** Moe

## Context

Owner directive (2026-12-14):
1. Use Telegram's native GIF/sticker system (`sendAnimation` / `sendSticker`) rather than cloud image generation for the delight system (zero latency/503 exposure).
2. Run the delight system strictly **in parallel** to the active session so reactions, GIF/sticker celebrations, and beats never block or serialize on the turn thread.
3. Make **Hybrid CodeMode** and **Escalation** **autonomous** in `core/run-turn!` instead of requiring manual steering buttons on the Telegram Flow Card.

## Decision

1. **Telegram-Native GIF & Sticker Delight (`bb-agent.telegram-delight`):**
   - Replace `gen_visual` (`generate_image`) delight chips with native Telegram GIF/sticker media (`default-mood-gifs` + persisted Steampunk Eileen stickers in `state/eileen-stickers.edn`).
   - Add a dedicated bounded daemon executor (`delight/run-parallel!`) so all reactions, milestone celebrations, and beats run strictly off the active session thread with isolated fail-open error handling.
2. **Autonomous Hybrid CodeMode (`bb-agent.core`):**
   - When a `:classic` turn reaches `:tools/auto-hybrid-after-rounds` (default `3`, opt-out via `:tools/auto-hybrid? false`), `core/run-turn!` autonomously promotes `active-cfg` to `:tools/mode :hybrid`, recomputes `round-tools` via `tools/active-definitions`, stamps `:turn/auto-hybrid? true`, and emits `:codemode/auto-promoted`.
3. **Autonomous Escalation (`bb-agent.core`):**
   - Autonomously escalates to `"strong"` tier (and `:escalation/model` / `:plan/escalation-model` if configured) on doom-loop nudge, cycle-2 repeat, plan step stall, **2+ consecutive tool-error rounds**, or **>= 60% round budget consumed without converging**, stamping `:turn/auto-escalated? true` and emitting `:infered/escalate`.
4. **Decluttered Flow Card (`bb-agent.telegram-delight`, `bb-agent.telegram-flow`):**
   - Remove manual `[⚡ CodeMode]` and `[🧠 Escalate]` buttons; keep only `[🛑 Stop]` as the emergency brake, while displaying autonomous promotion/escalation beats on the Flow Card.

## Consequences

- Zero manual button-babysitting for CodeMode or Escalation — the harness adapts mid-turn on its own.
- Delight runs in parallel on its own daemon pool using native Telegram GIFs/stickers with zero image-gen dependency.
- 2 new deterministic chaos probes (**230/230 probes**), zero new dependencies.
