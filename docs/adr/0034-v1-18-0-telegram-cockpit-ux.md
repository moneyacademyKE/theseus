# ADR 0034: Telegram Cockpit Power-UX & Balanced HTML Chunking (`v1.18.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Long code blocks on Telegram previously risked splitting mid-`<pre>` / mid-`<code>` (triggering 400 entity parse errors), and mobile operators needed a single unified cockpit dashboard + inline button controls for modes, orchestrator, outbox replay, and ready beads.

## Decision

1. **HTML-Safe Splitter & Mobile Visuals (`src/bb_agent/telegram_rich.clj`):**
   - Added `split-message-html-safe` tracking `<pre>`, `<code>`, `<b>`, `<i>`, `<s>`, `<u>`, `<blockquote>` across chunks and auto-closing/reopening open tags cleanly at every chunk boundary.
   - Added monospace `progress-bar` and Unicode `sparkline`.
2. **Telegram Cockpit Companion (`src/bb_agent/telegram_cockpit.clj`):**
   - Unified `/status` dashboard (`status-dashboard`) and `/resume` shortcut (`resume-shortcut!`).
   - Inline keyboards (`cockpit-keyboard`, `mode-keyboard`, `orchestrator-keyboard`), Bot-API-compliant `<=64B` callback codec (`encode-callback`/`decode-callback`), fault-isolated `handle-cockpit-callback!`, and trailing-edge `make-coalescer` burst rate limiter.
   - Wired `cockpit:` callback routing into `telegram_approval_ui.clj` and `/status` + `/resume` into `telegram_intake.clj`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 179/179 suites named & required, 0 never-run.
- `bb-agent.telegram-cockpit-test` + `e2e.telegram-test`: 9 tests, 75 assertions, 0 failures, 0 errors.
