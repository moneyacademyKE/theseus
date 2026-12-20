# ADR 0194 — Wire Structured Parent Checkpoint Handoffs into `spawn_subagent` (`v1.193.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness
- **Seam:** `src/bb_agent/subagent.clj`, `src/bb_agent/tools.clj`

## Context

`bb-agent.compression/build-handoff-packet` (ADR 0132) was built to synthesize priority-bounded cross-session/subagent handoff packets (`:must` objective, modified `:files`, and `:failed`/rejected paths; `:normal` `:decisions` and `:pending`; `:low` `:facts` and prose summary tiers). However, a live wiring audit revealed **zero live callers** of `build-handoff-packet` anywhere in `src/` — only a chaos probe invoked it.

As a result, when a long-horizon parent session with a compaction checkpoint spawned a child via `spawn_subagent`, the child started completely blind to:
- Which files the parent had already modified (`:files`),
- Which dead-end attempts had already failed (`:failed`),
- Which decisions and pending steps were already established (`:decisions`, `:pending`).

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + Claude Code / OpenHands / Cline)

### Feature Comparison Matrix

| Capability | OpenCrabs | Claude Code / OpenHands | Theseus Before (`v1.192.0`) | Theseus After (`v1.193.0`) |
| --- | --- | --- | --- | --- |
| Structured parent checkpoint (`files`, `failed`, `decisions`) | Session summary | Checkpoints / manual `handoff.md` | Built in `compression.clj` | Same (`compression/load-checkpoint`) |
| Automatic bounded handoff injection into subagents | Manual prompt copy | Isolated child unless manually briefed | **Unwired (0 callers in `src/`)** | Automatically injected in `subagent/run-subagent!` (`<= 1600` chars) |
| Explicit opt-out for clean-room child tasks | N/A | N/A | N/A | `include_handoff: false` skips injection cleanly |
| Observable receipt metadata | None | None | None | Returns `:subagent/handoff-attached?` & `:subagent/handoff-chars` |
| Dependencies & I/O cost | N/A | Disk / LLM summary | Zero extra deps | Zero extra deps, single local EDN read (`< 1ms`) |

### Benefits & Tradeoffs

- **Benefits:**
  - Eliminates dead-code drift by wiring `compression/build-handoff-packet` into its exact intended live seam (`subagent/run-subagent!`).
  - Prevents subagents from repeating already-failed parent approaches or re-discovering modified files on long-horizon tasks.
  - Strict `1600`-char priority budget guarantees `:files` and `:failed` survive while never bloating the child's context window.
  - Zero-cost no-op when the parent session has no checkpoint (or empty memory/tiers) or when `include_handoff: false` is passed.
- **Tradeoffs:**
  - Injects up to `1600` characters (~400 tokens) into child prompts when a parent checkpoint exists; mitigated by priority eviction (`:must` > `:normal` > `:low`) and the explicit `include_handoff: false` opt-out for clean-room subagents.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| Pass raw parent message history to subagent | Low | Negative (propagates context rot + blows child token budget) | Reject |
| Require LLM to manually summarize parent state into every `prompt` | Zero code | Low (models routinely forget failed attempts and file paths) | Reject |
| **Wire existing `compression/build-handoff-packet` into `subagent/run-subagent!` with `include_handoff` toggle** | **Very Low (~20 LOC)** | **High (activates existing priority handoff engine on every live subagent)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Only attaches when `load-checkpoint` returns non-empty `:memory` (any of `:files`, `:failed`, `:decisions`, `:pending`, `:facts`) or `:tiers`, and never alters prompts when no checkpoint exists.
- **Latency:** Single local EDN file read + pure in-memory `compress-handoff` (`< 1ms`).

## Decision

Wire `bb-agent.compression/load-checkpoint` and `bb-agent.compression/build-handoff-packet` into `bb-agent.subagent/run-subagent!` with an optional `include_handoff` boolean (default `true`), advertise `include_handoff` in `src/bb_agent/tools.clj`, and pin the live wiring with a unit test + deterministic chaos probe.

## Empirical Receipts

- **Baseline (`v1.192.0`):** `subagent/run-subagent!` with a saved parent checkpoint (`:files ["src/a.clj"]`, `:failed ["regex-patch"]`) delivered `0/2` parent handoff facts to the child runner.
- **After (`v1.193.0`):** Child receives `2/2` (`Files: src/a.clj` and `Failed/Rejected: regex-patch`) bounded under `1600` chars with `:subagent/handoff-attached? true`, while `include_handoff: false` delivers the bare prompt cleanly (`:subagent/handoff-attached? false`).
