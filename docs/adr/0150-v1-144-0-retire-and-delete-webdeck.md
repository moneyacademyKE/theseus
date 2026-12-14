# ADR 0150 — Retire and Delete Web Deck (`v1.144.0`)

- **Date:** 2026-12-14
- **Status:** Accepted & Shipped (`v1.144.0`)
- **Supersedes:** Web Deck UI / Mini App / `com.theseus.web` launchd daemon

## Context

Owner declared Web Deck a Theseus non-goal (Telegram `topic-757`) and instructed full deletion (`"delete webdeck"`). Maintaining a parallel HTTP/SSE web cockpit, Mini App signing layer, JS module graph, and second launchd service (`com.theseus.web`) added surface area, test weight, and maintenance overhead while Telegram + CLI are the sole active operator surfaces.

## Decision

1. **Unload and remove `com.theseus.web`:** Booted out `gui/$(id -u)/com.theseus.web` and deleted `~/Library/LaunchAgents/com.theseus.web.plist*`. Only `com.theseus.telegram` remains.
2. **Delete Web Deck frontend, backend, scripts, and tests (`69` files removed via `git rm`):**
   - `web/`, `test/web/`, `scripts/check_web_graph.bb`
   - `src/bb_agent/{web,web_a2a,web_auth,web_beads,web_data,web_extras,web_lane,web_routes,web_search,web_turn,telegram_miniapp}.clj`
   - `test/e2e/{web_test,web_a2a_test}.clj`
   - `test/bb_agent/{web_deck,web_search,web_data_identity,web_tool_history,web_turn_identity,telegram_miniapp,telegram_miniapp_route,test_miniapp_signing,v164_web_headers_and_secret_firewall,v168_ansi_osc_sanitization_and_web_csrf,v175_sse_replay_and_shutdown_drain,v177_web_data_cache_and_processhandle}_test.clj`
3. **Preserve non-Web-Deck utilities at their minimal seams:**
   - `src/bb_agent/web_http.clj`: trimmed to bounded HTTP body/JSON parsing (`read-bounded-bytes`, `read-bounded-string`, `parse-json-body`) required by `bb-agent.notify-listen`.
   - `src/bb_agent/web_artifacts.clj`: preserved untouched as required by `bb-agent.tool.web`.
4. **Clean remaining wiring & certification:**
   - `bb-agent.telegram-intake`: `/deck` now replies `"Web Deck is retired (ADR 0150). Use Telegram or the CLI directly."`
   - `bb-agent.certification`: removed `web/js/agent-canvas.js` and `:web-graph` check; redistributed `:chaos-probes` weight `25 -> 35` (total `100`).
   - `bb-agent.chaos-probes-v196` & `bb-agent.chaos-probes-hardening`: removed 10 Web Deck probes (`230 -> 220` probes).
   - Stripped Web Deck-only `deftest`s and unused requires from 21 mixed test suites, removed Web Deck entries from `bb.edn` and `.github/workflows/tests.yml`.

## Verification Receipts

- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb test-roster . --fail-on-ghost`: `312` files on disk, `312` named, `312` required, `0` never-run, `0` ghost (`exit=0`)
- Cleaned test suites + `chaos-certification-test`: `84` tests / `486` assertions (`0` failures, `0` errors) across 21 suites, **220/220 chaos probes**
- `bb certify`: **100/100 (Grade A+)**, Certified: YES (`exit=0`)
