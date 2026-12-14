# ADR 0142: Live Archetype Auto-Routing Across Normal Turns, Code Mode & `/archetype` (`v1.133.0`)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Release:** `v1.133.0`

## Context

An empirical audit of `/Users/moe/theseus/state/receipts/*.jsonl` (16,089 live tool calls) revealed that `bb-agent.archetypes` had **0 production activations** because it was only wired into `subagent.clj` (`spawn_subagent`, 0/16,089 calls). Normal turns (`core/run-turn!`), Code Mode child agents (`workflow.clj`), and Telegram/Web Deck never resolved or surfaced archetypes.

## Decision

1. **Zero-LLM-Call Intent Router (`archetypes/infer-archetype`):**
   - Pure deterministic classifier mapping explicit task intent in a prompt to the matching talk-grounded archetype (preserving Eileen's default voice on ordinary chat — returns `nil` when no specialized lens fits):
     - Security/CVE/injection/SSRF/secret audit → `:security-auditor`
     - Debug/crash/race/stacktrace/flaky/repro → `:scientific-debugger`
     - PR review/audit/diff critique/spec check → `:spec-auditor`
     - Architecture/design/gap analysis/trade-offs → `:hammock-architect`
     - Release/deps/changelog/semver/upgrade → `:dependency-steward`
     - Perf/latency/throughput/profile/optimize → `:dataflow-optimizer`
     - Clojure/REPL/Babashka/macro/edamame → `:repl-scientist`
2. **Live Wiring (`core/run-turn!`, `workflow.clj`, `telegram_intake.clj`, `bot_commands.clj`):**
   - `core/run-turn!` resolves the active archetype from explicit `:archetype/mode` (`:off` disables, explicit archetype keyword/string pins, `:auto` default runs `infer-archetype`), injects `archetypes/format-directive` into the round's system prompt, stamps `:turn/archetype` on the turn map, and emits `{:status :archetype/active :archetype id :source :pinned/:auto}` to the live status card.
   - `workflow/default-run-agent` resolves `:role` through `archetypes/resolve-archetype` and uses `archetypes/format-directive` when matched (falling back to `[Role: ...]` for freeform roles).
   - Added `/archetype [auto|off|<name>|list]` in `telegram_intake.clj` and `bot_commands.clj` to inspect, pin, or disable live.

## Consequences

- Archetypes now fire deterministically on real engineering turns and Code Mode child agents with zero LLM overhead and zero new dependencies.
- Ordinary chat stays 100% plain Eileen; engineering turns gain sharp talk-grounded mental models + visible activation.
