# ADR 0148: 1-Tap Highest-Utility Next Action Button & Sticker Removal (`v1.139.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.139.0`
- **Owner:** Moe

## Context

Owner directive (2026-12-14):
1. Replace the `[🛑 Stop]` button on the Telegram Flow Card with a 1-tap button that activates the **highest-utility next action** so you rarely have to type.
2. Remove the sticker subsystem completely (keep native Telegram GIFs via `sendAnimation`).

## Decision

1. **Highest-Utility Next Action Button (`bb-agent.telegram-delight`, `bb-agent.telegram-intake`):**
   - `highest-utility-next-action [session-id]` deterministically prioritizes: (a) unfinished active plan step → continue & verify, (b) top ready Bead in `.beads/tasks.edn` → claim & execute with Red/Green TDD, (c) fallback → inspect git/PRs/heal state and execute the single highest-utility engineering move.
   - `steering-keyboard` now renders that dynamic 1-tap `chip:auto_next` button in place of `[🛑 Stop]`.
2. **Sticker Removal:** Deleted `src/bb_agent/telegram_stickers.clj`, removed local `/Users/moe/theseus/state/stickers/` & `eileen-stickers.edn`, deleted the Telegram sticker set `eileen_theseus_by_eileenslybot` via `deleteStickerSet`, and simplified `telegram_media` & `maybe-celebrate!` to pure Telegram GIFs (`sendAnimation`).

## Consequences

- One tap on Telegram drives the highest-leverage next task with zero typing.
- Delight media is strictly Telegram-native GIFs (`default-mood-gifs` + `sendAnimation`), with zero sticker state or maintenance overhead.
