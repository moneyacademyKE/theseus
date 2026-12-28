# ADR 0316 — `:tools/enable-optional :all` & Full Tool Accessibility (`v2.114.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Even after enabling individual optional tools in `config.edn`, newly added tools (`blood_session_scan`, `blood_brain_search`, `blood_bankai`, `blood_unison`) shipped dormant and blocked from the LLM, while `:tools/mode :hybrid` deferred 28 of 41 tools behind `discover_tools`. Owner directive (2026-12-28): *"all tools should always be accessible to the llm."*

## Decision

1. Extend `tools/enabled-set` to accept `:tools/enable-optional :all` (or `"all"`), enabling every tool in `optional-tools` without manual allowlist maintenance.
2. Configure live `/Users/moe/Theseus/config.edn` with `:tools/enable-optional :all` and `:tools/mode :classic` so all 41 tools (40 on headless CLI without chat-unbound `telegram_send_file`) are directly advertised on Turn 0, while deep 3+ round turns still auto-promote into Turbo Code Mode (`🧩 codemode`) where every tool remains callable inside `run_workflow`.

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.codemode-v2-test` → PASS (`0` failures, `0` errors).
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
