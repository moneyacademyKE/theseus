# ADR 0149: Autonomous Pure CodeMode Promotion & Streak-2 Shell Batching (`v1.140.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.140.0`
- **Owner:** Moe

## Context

Empirical audit of `topic-757` on `v1.139.0` (`t3`: 76 calls, `auto-hybrid? true`) showed that while batch `read_file` achieved 91% adoption (`20/22` reads) and `run_workflow` rose from 0 → 4 calls, single-command `shell` still accounted for `34/76` calls (45%) with `0` uses of `shell {:commands [...]}`. Because `:hybrid` still advertised raw `shell`, the model defaulted to muscle-memory 1-command shell loops.

## Decision

1. **Auto-Promote to Pure `:codemode` (`bb-agent.core`):** After `:tools/auto-hybrid-after-rounds` (default `3`), `core/run-turn!` now promotes `:classic` (or `:hybrid`) turns to **`:codemode`** (3 tools: `run_workflow`, `discover_tools`, `plan` — >85% schema reduction; configurable via `:tools/auto-codemode-target`, default `:codemode`), mechanically hiding raw `shell` so multi-step exploration & verification collapse into `run_workflow` (`t/shell`, `t/read-file`, `t/search`).
2. **Tighten Streak Nudger to `>= 2` (`bb-agent.tool-efficiency`):** Fire the batch/CodeMode nudge on 2+ consecutive single-command `shell` or single-path `read_file` calls (down from 3+) with a concrete `shell {:commands [...]}` / `run_workflow` hint.

## Consequences

- Heavy turns lose raw `shell` after round 3 and naturally collapse 10–30 shell round-trips into 1–3 `run_workflow` calls.
- Back-to-back single `shell` calls get steered on round 2 before habits lock in.
- Zero new dependencies; `bb certify` 100/100 (Grade A+).
