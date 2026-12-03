# ADR 0036: Deterministic Lifecycle Hooks Engine (`v1.20.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Prompt rules (`AGENTS.md`, skills, guidelines) are advisory context that frontier or smaller models can drift away from on long multi-turn runs. Leading terminal harnesses (Claude Code, Codex CLI) enforce hard safety & hygiene boundaries outside the LLM context window via deterministic lifecycle hooks backed by a strict exit-code contract.

## Decision

1. **Layered Hook Registry (`src/bb_agent/hooks.clj`):**
   - Discovers and merges `.theseus/hooks.edn` (project), `~/.theseus/hooks.edn` (global), and built-in `preset-hooks` (`protect-env`, `block-force-push`, `block-root-rm`), deduped by `:id`.
   - Supports 6 lifecycle events (`:session-start`, `:user-prompt-submit`, `:pre-tool-use`, `:post-tool-use`, `:subagent-start`, `:stop`) with `:tool`, `:path-glob`, `:command-re`, and `:mode` filters.
2. **Exit-Code Contract & Subprocess Safety (`run-hooks!`):**
   - `exit 0` = `:allow` (parses optional JSON stdout `{updatedInput, additionalContext}`), `exit 2` = `:block` (hard block returning stderr reason and short-circuiting), other non-zero / timeout = `:warn` (`:fail-open`) or `:block` (`:fail-closed`) with per-hook timeout (`p/destroy-tree`).
3. **CLI, Chat & HTTP API Wiring:**
   - Added `bb hooks`, `/hooks` across Telegram/Web chat commands (`telegram_intake.clj`), and `GET /api/hooks` + owner-only `POST /api/hooks` (`explain`/`toggle`) in `web_routes.clj` + `web.clj`.

## Verification

- Red/Green TDD (`bb-agent.hooks-test`): 3 tests, 22 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/hooks.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 181/181, 0 never-run; `bb test:fast`: exit 0.
