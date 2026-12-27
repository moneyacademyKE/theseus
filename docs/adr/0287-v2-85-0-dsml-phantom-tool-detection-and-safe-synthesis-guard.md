# ADR 0287 — DeepSeek/DSML Phantom Tool-Call Detection & Safe Synthesis Guard (`v2.85.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.85.0`

## Context

When a tool-less synthesis call (`:provider/tools []`) ran on `combo` after a `progress_guard` halt, the upstream model emitted raw DeepSeek DSML markup (`<｜DSML｜ calls><｜DSML｜ invoke name="shell">...</｜DSML｜ calls>`) as plain assistant text. Two gaps let it leak directly as the final reply:

1. `truncation/phantom-xml-re` only matched `<function_calls>`, `<antml:function_calls>`, `<tool_call>`, and `<invoke name=`, missing fullwidth/ASCII pipe DSML and `tool_call_begin` markers (`<｜DSML｜`, `<|DSML|>`, `<|tool_calls_section_begin|>`).
2. All three tool-less synthesis sites in `src/bb_agent/core.clj` (`deadline-synthesis`, `max-rounds-synthesis`, `progress-guard-synthesis`) accepted any non-blank `(:content synth-resp)` without checking `trunc/phantom-xml-tool-call?`.

## Decision

1. Extend `phantom-xml-re` in `src/bb_agent/truncation.clj` to catch `<[|｜]\s*(?:DSML|tool_calls?_section_begin|tool_call_begin)\s*[|｜]`.
2. Add `truncation/safe-synthesis-text` and route all three tool-less synthesis sites in `src/bb_agent/core.clj` through it so phantom XML/DSML replies fall back cleanly to the structured guard summary.
