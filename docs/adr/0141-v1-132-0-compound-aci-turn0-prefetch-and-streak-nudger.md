# ADR 0141: Compound ACI Tools, Turn-0 Deterministic Prefetcher & Streak-to-CodeMode Nudger (`v1.132.0`)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Release:** `v1.132.0`
- **Gap Analysis:** [theseus-toolcall-reduction-effectiveness-gap-analysis-2026-12-14.md](../audits/theseus-toolcall-reduction-effectiveness-gap-analysis-2026-12-14.md)

## Context

Empirical profiling of **15,850 real tool calls** in `/Users/moe/theseus/state/receipts/` revealed that just three tools (`shell` 45.4%, `bb_eval` 21.5%, `read_file` 16.1%) account for **83.0%** of all calls, and over **60%** of transitions are sequential same-tool chains (`shell→shell` 5,242×, `bb_eval→bb_eval` 2,368×, `read_file→read_file` 1,090×).

## Decision

Implement Wave 1 + Wave 2 with zero new dependencies:
1. **Batch `read_file` (`paths: [...]`)** in `src/bb_agent/tool/file.clj`: reads multiple files/line ranges in one round-trip with per-file budgeting.
2. **Compound `edit_file` (`verify_cmd` + fuzzy-match ±15 lines on `old_text` miss)** in `src/bb_agent/tool/file.clj`: runs optional inline verification immediately after edit; when `old_text` misses, returns ±15 real lines around the closest fuzzy match to eliminate blind `read_file` retry rounds.
3. **`search` `context_lines`** in `src/bb_agent/tool/file.clj`: optional `context_lines` (`0..10`) includes surrounding lines inline to cut `search → read_file` ping-pong.
4. **Batch `shell` (`commands: [...]`) + Failure Footprint Extractor** in `src/bb_agent/tool/process.clj`: runs sequential commands (`fail_fast` default) in one round-trip and attaches `:failure/footprint` (extracted `file:line`, `FAIL in`, `Error`/`Exception` lines) on non-zero exit.
5. **Turn-0 Deterministic Context Prefetcher (`src/bb_agent/prefetch.clj`, `<150 LOC`, registered in `certification/core-new-modules`)**: before round 1 of `core/run-turn!`, extracts file paths explicitly named in the user prompt and pre-injects a bounded block (`git status --short` + branch + mentioned file slices) with zero LLM calls.
6. **Streak-to-CodeMode Nudger (`src/bb_agent/tool_efficiency.clj`)**: flags 3+ consecutive `shell` or `read_file` streaks and steers toward batch params or `run_workflow` (`t/*` Code Mode).

## Consequences

- Directly targets 83% of production tool-call burn while raising first-try edit accuracy and round-1 context grounding.
- Zero new `bb.edn` dependencies; `bb certify` remains `100/100` (Grade `A+`).
