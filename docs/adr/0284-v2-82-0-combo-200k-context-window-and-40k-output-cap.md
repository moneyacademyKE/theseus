# ADR 0284 — Add `combo` & `opencrabs` (200K Window / 40K Output Cap) to `model-token-prefixes` (`v2.82.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.82.0`

## Context

Forensic inspection of `:context/telemetry` on repeated 3-empty-reply stalls when generating 200–400 LOC files with `"combo"` revealed `:window-tokens 32000`. Because `"combo"` was not listed in `compression-budget/model-token-prefixes`, `model-context-tokens` fell back to `default-model-tokens` (`32000`) and `bounded-output-tokens` capped `max_tokens` at `20% × 32000 = 6400` tokens. Reasoning + large `write_file` payloads consumed all 6,400 tokens during reasoning before emitting a single content or `tool_calls` token.

## Decision

Add `["combo" 200000]` and `["opencrabs" 200000]` to `model-token-prefixes` in `src/bb_agent/compression_budget.clj`, giving `"combo"` a 200K context window and a 40,000-token bounded output cap (`6.25×` increase).
