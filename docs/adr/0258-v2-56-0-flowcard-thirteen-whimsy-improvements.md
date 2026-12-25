# ADR 0258: 13 Flow Card Improvements (Whimsy Retained) (`v2.56.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.56.0`)

## Context

`src/bb_agent/telegram_flow.clj` had grown to 670 LOC, complecting pure HTML formatting, compression, and preview windowing with stateful Telegram HTTP delivery. Meanwhile, modern Theseus tools (`run_workflow`, `repo_map`, `beads_task`, `session_search`) fell through to raw `(pr-str args)`, per-tool latency was invisible, Eileen's whimsy lines repeated statically on long turns, mid-stream partial HTML tags could trigger Telegram `400` parse errors, fixed 400ms edit pacing risked `429` flood waits on 100-tool marathons, deleted Flow Cards wedged permanently, and `:progress/nudge` / `:progress/halt` / `:effort/active` events were invisible on the card.

## Decision

1. **Decomplect pure rendering into `src/bb_agent/telegram_flow_render.clj`** (`392 LOC`), shrinking `src/bb_agent/telegram_flow.clj` to `450 LOC` (both `<500 LOC`).
2. **Modern `tool-context` hints** for `run_workflow` (extracts workflow helper call chain), `repo_map`, `beads_task`, `session_search`, `skill_manage`, `tg_userbot`, and `memory`.
3. **Per-tool elapsed timing (`>= 1s`)** on completed calls + **live running elapsed badge (`>= 5s`)** on active in-flight calls.
4. **Elevated Whimsy (`telegram_delight.clj`):** Rotating Eileen whimsy pools for read/edit/run/failed/CodeGraph/workflow phases, dedicated CodeGraph/Workflow/Beads beats, and whimsical settled sign-offs (`settled-beat`).
5. **Live Effort/Mode Pill & Richer Settled Footer:** Shows `⚡ high` / `🧠 max` / `🧩 codemode` in the header, plus non-fatal hiccup counts and `run_workflow` inner-op counts in the settled footer.
6. **Resilience:** `balance-html-tags` prevents mid-stream `400 can't parse entities`, failure-spotlight preserves the most recent dropped failure under truncation, adaptive edit pacing (`400ms → 800ms → 1500ms`) prevents `429` storms, `do-upsert!` self-recovers on `message to edit not found`, and `core.clj` emits `:effort/active`, `:progress/nudge`, and `:progress/halt`.

## Consequences

- Flow Cards stay under 4096 chars with zero broken HTML, zero deleted-card wedges, richer live telemetry, and livelier Eileen whimsy.
- All three Flow/Delight modules sit cleanly under 500 LOC (`392` / `450` / `440` LOC) with zero new dependencies.
