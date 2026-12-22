# ADR 0247: Round-1 Code Mode, Zero Cache-Bust, Compound Batch Primitives, & Dynamic Reasoning Effort (`v2.46.0`)

- **Status:** Accepted
- **Date:** 2026-12-22
- **Release:** `v2.46.0`

## Context

Benchmarking `tools/active-definitions` revealed why Code Mode still paid a heavy latency tax even after `v2.45.0`:
- `:tools/mode :classic` advertises **34 tools (`36,987` chars ≈ 9,250 tokens)** on Rounds 1–3, then auto-promotes to `:codemode` (**3 tools, `2,780` chars — 92.5% smaller**) at Round 4 — **invalidating the entire LLM prompt KV-cache mid-turn**.
- `:tools/mode` was not registered in `doctor.clj`'s `known-config-keys`, blocking Round-1 `:codemode` in `config.edn`.
- Common multi-step patterns (`git_status` + `git_log` + `list_files`, multi-pattern `search`, multi-file `edit_file`) still required custom `parallel` lambdas.

## Decision

1. **Enable Round-1 `:tools/mode :codemode` (`src/bb_agent/doctor.clj`, `config.edn`):**
   - Registered `:tools/mode` in `doctor.clj` `known-config-keys` and enabled `:tools/mode :codemode` in live `config.edn` — cutting tool-schema tokens by **92.5%** from Round 1 and keeping the prompt KV-cache 100% stable across the whole turn.
2. **Dynamic Reasoning Effort (`src/bb_agent/core.clj`, `config.edn`):**
   - Run normal turns at `:reasoning-effort "low"` (~3–5s/round) and automatically promote `:reasoning-effort` `"low"` → `"high"` in `core.clj` whenever `should-escalate?` fires (consecutive errors, doom-loop, progress-guard nudge, or plan stall).
3. **Compound Batch Primitives (`src/bb_agent/workflow.clj`, `src/bb_agent/tools.clj`):**
   - Added `(inspect-repo dir)`, `(grep-many patterns dir)`, and `(edit-many edits)` directly into `workflow.clj`'s SCI bindings and `codemode-prompt-block`.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `13/13 [OK]` (`exit=0`)
- `bb-agent.progress-guard-test` + `bb-agent.workflow-test`: `Ran 22 tests containing 88 assertions. 0 failures, 0 errors.` (`exit=0`)
