# ADR 0033: Web Deck UX — Fuzzy Command Palette, Live Ops Drawer & Micro-Interactions (`v1.17.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

With `/api/health`, `/api/outbox/replay`, `/api/orchestrator`, `/api/beads`, `/api/modes`, and `/api/checkpoints` live on the backend, the Web Deck needed a unified operator cockpit drawer and instant keyboard-first navigation without introducing build tooling or breaking the strict ES-module graph gate (`scripts/check_web_graph.bb`).

## Decision

1. **Live Ops Drawer & Toasts (`web/js/ops-drawer.js`, `web/index.html`, `web/css/pinball.css`):**
   - Added `#ops-dialog` (`cockpit-ops-btn` or `g o`) displaying live Runtime Health, one-click Outbox Dead-Letter Replay, Mode pill switcher, Autonomous Orchestrator launcher/monitor/stop, Beads ready queue, and Time-Travel Checkpoints.
   - Added accessible `#toast-stack` (`showToast`, `aria-live="polite"`) and `isEditableTarget` guard for `g`-chords.
   - Zero `innerHTML`; semantic CSS tokens only; visibility-paused auto-refresh; whitelisted `/js/ops-drawer.js` in `web.clj`.
2. **Fuzzy Command Palette (`web/js/command-palette.js`):**
   - Upgraded with subsequence `fuzzyScore` matcher, MRU boost via `localStorage`, ARIA `aria-activedescendant`, `Home`/`End` navigation, `g o` / `g c` / `g h` chords, and 30+ wired commands.

## Verification

- `bb scripts/check_web_graph.bb`: 22 files, 0 missing exports, 0 unparsed forms, 0 anti-slop violations.
- `bb test:fast`: exit 0 (`bb lint` 0/0, goal suite pass, `24/24` Node web tests pass).
- `e2e.web-test`: full green pass.
