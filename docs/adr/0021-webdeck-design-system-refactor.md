# ADR 0021: Web Deck Precision Observatory Design System & DX Refactor

- **Date:** 2026-11-28
- **Status:** Accepted

## Context

The Web Deck accumulated 5 competing stylesheets (`deck.css`, `content.css`, `login.css`, `cockpit.css`, `cyberpunk.css`) overriding `:root` variables twice, ungated hover glows, box-shadow keyframes on 1s SSE ticks, no `prefers-reduced-motion` on interactive controls, non-IME-safe Enter-to-submit handlers, and a 550-LOC `web/js/cockpit.js`.

## Decision

1. **4-layer token CSS architecture (`web/css/tokens.css`, `deck.css`, `cockpit.css`, `content.css`):** Retire `cyberpunk.css` and `login.css`; adopt a calm, high-contrast Precision Observatory dark palette (`color-scheme: dark`, WCAG AA+, tabular monospace telemetry, compositor-only live column rails, tactile `:active { transform: scale(0.97) }`, pointer-fine hover gating, and reduced-motion discipline).
2. **Modern Web Platform Primitives:** Declarative `closedby="any"` on modal dialogs with Safari click-outside fallback; `@starting-style` + `transition-behavior: allow-discrete` + `overlay` with `data-closing` exit fallback; `content-visibility: auto` + `contain-intrinsic-size` on off-screen cards/bubbles; IME-safe `isComposing || keyCode === 229` on Enter-submit.
3. **Instant `⌘K` Command Palette (`web/js/command-palette.js`):** Zero-animation keyboard-triggered operator palette (Raycast discipline) for column jumps, slash commands, density toggle, and telemetry inspector.
4. **Module split (`web/js/cockpit.js` + `web/js/cockpit-jobs.js`):** Keep every web JS/CSS file under 500 LOC with zero `npm` and zero build step.

## Consequences

- Full compliance with `modern-web-guidance`, `design-engineering`, `frontend-design`, `emil-design-eng`, `apple-design`, and `review-animations`.
- 100% compatibility with `scripts/check_web_graph.bb`, `test/web/*.test.mjs`, and `bb-agent.web-deck-test`.
