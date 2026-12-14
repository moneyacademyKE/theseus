# ADR 0146: Custom Eileen Sticker Pack, Telegram Polls → Taste Loop, Eileen Zine & Image-Model Fallback (`v1.137.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.137.0`
- **Owner:** Moe

## Context

Live smoke-testing of `image_gen/generate!` against `api.inferhub.dev/v1` showed `oai/gpt-image-2.6-sunburst` is enabled but subject to transient `503 no_capacity` windows. Meanwhile, `telegram_media` & `maybe-celebrate!` had no registered sticker pack or `:mood-media` file IDs yet, taste calibration required manual typing, and `maybe-curiosity-ping!` was not yet wired into `telegram_lifecycle.clj`.

## Decision

1. **Image-Model Fallback Chain (`bb-agent.image-gen`):** Automatically cascade across `(:image/models cfg)` (default `["oai/gpt-image-2.6-sunburst" "oai/gpt-image-2.6-flare" "mm/MiniMax-H3-Image-Highspeed" "alitp/qwen-image-3.0-pro"]`) on `503`/`429`/`403`, returning `:tried-models` on exhaustion.
2. **Custom Eileen Sticker Pack (`bb-agent.telegram-stickers`):** Convert PNGs to Telegram-spec `512×512` WebP via `ffmpeg`, register/inspect packs via Bot API `createNewStickerSet` / `getStickerSet`, and persist live mood `file_id`s to `<home>/state/eileen-stickers.edn` (auto-loaded by `delight/maybe-celebrate!` without editing `:forbidden` `config.edn`).
3. **Telegram Native Polls → `bb-agent.taste` (`bb-agent.telegram-polls`, `telegram_lifecycle.clj`, `tools.clj`, `tool.clj`):** Expose `telegram_poll` tool (`sendPoll`, non-anonymous) + persist active polls to `<home>/state/active-polls.edn`; add `"poll_answer"` to `allowed_updates` and route votes to `polls/handle-poll-answer!`, recording structured positive signals directly into `bb-agent.taste`.
4. **Morning "Eileen Zine" (`bb-agent.telegram-delight`, `telegram_intake.clj`, `telegram_lifecycle.clj`):** Combine `rsi/digest` `:wins` + top ready Bead + optional generated visual header into a crisp 1-panel Zine, wired to `/zine` (on demand) and opt-in 24h `maybe-curiosity-ping!` in `telegram_lifecycle.clj`.

## Consequences

- Eileen owns her own registered Telegram sticker set (`eileen_theseus_by_eileenslybot`) and celebrates real milestones automatically.
- Every Telegram poll vote trains `bb-agent.taste` with zero extra typing.
- `/zine` and opt-in daily curiosity pings keep momentum alive between tasks.
- Zero new dependencies; 100% offline-testable via injectable transports; 2 new chaos probes (**228/228 probes**).
