# ADR 0272 — 5× Tool-Call Reduction via Karpathy Autoresearch: Multi-File `edit_file {:files}`, Full `:cwd` Batch Resolution, & `:hybrid` Discipline (`v2.70.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.70.0`

## Context

Empirical comparison across Antigravity (`p50 = 11` tool calls/task), OpenCrabs (`p50 = 10`), and Theseus (`p50 = 26`) motivated a deterministic 5-task Karpathy Autoresearch hillclimb (`scripts/hillclimb_toolcalls.clj`) measuring live `core/run-turn!` completions on `opencrabs/combo`.

Baseline (`Exp 0`) passed `5/5` tasks in **42 tool calls** (`mean = 8.40`), **8 errors**, and **148.9s** wall-clock. Iterative trace forensics exposed three class-of-defect root causes:

1. **Incomplete `:cwd` path resolution (`src/bb_agent/tool.clj`):** `run-request!` only resolved `[:tool/args :path]`, ignoring `:paths` (batch `read_file`), `:edits` (`clj_edit op=tx`), `:files`, missing `:path` on `search`/`list_files`, and failing to inject `:cwd` for `edit_file`'s inline `:verify_cmd` (causing `verify_cmd` to run inside `src/demo/` instead of workspace root).
2. **Missing active `:cwd` in `:hybrid` prompt (`src/bb_agent/workflow_helpers.clj`):** `:hybrid` shared the `:codemode` prompt, nudging models into `run_workflow` for trivial edits and omitting `(:cwd cfg)` (causing hallucinated repo paths).
3. **Single-file `edit_file` bottleneck (`src/bb_agent/tool/file_edit.clj`):** Multi-file refactors required N sequential `edit_file` calls plus a separate `shell` verification call.

## Decision

1. **Complete `:cwd` argument resolution (`src/bb_agent/tool.clj`):** Resolve relative paths across `:path`, `:paths` (strings + maps), `:edits`, `:files`, default missing `search`/`list_files` `:path` to `cwd`, and inject `:cwd` for inline `:verify_cmd` & REPL reload.
2. **Multi-file `edit_file {:files [...] :verify_cmd "..."}` (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`):** Edit up to 12 files in one tool call and run a single workspace-root `:verify_cmd` after all files succeed.
3. **Dedicated `:hybrid` minimal-call prompt (`src/bb_agent/workflow_helpers.clj`):** Inject active `cwd`, teach 1-call batch `read_file {:paths}` + 1-call `edit_file {:files :verify_cmd}`, and reserve `run_workflow` for 5+ file fan-outs / CodeGraph queries.

## Consequences

- On the 5-task Karpathy benchmark (`opencrabs/combo`), tool calls dropped from **42 → 8** (**5.25× reduction**, `mean 8.40 → 1.60`), errors dropped **8 → 0**, pass rate stayed **5/5 (100%)**, and wall-clock dropped **148.9s → 52.0s (2.86× faster)**.
- Zero new dependencies; all touched files `<500 LOC`.
