# ADR 0238 — RSI Topic Forensic Wart Fixes: `/model` Session-Override Sync, `tool/common` Alias & Array-Map Heal, and `run_workflow` 1-Arg `parallel` + Sandbox Hints (`v2.37.0`)

- **Status:** Accepted
- **Date:** 2026-12-21
- **Pillar:** Pillar 4 — Agent Effectiveness (Class-of-Defect Repair from `rsi` topic 1018 forensic audit)
- **Benchmark Bar:** OpenCrabs

## 1. Forensic Evidence (`telegram--1004253270604-topic-1018.edn`)

Analysis of 55 turns (`3,063` tool calls, `236` errors) in the live `rsi` Telegram topic uncovered three concrete harness warts:
1. **`/model` vs. per-session metadata drift (Turns #50, #53, #54):** Topic 1018 had a per-session `:model` override in `state/session-metadata/<sid>.edn`, yet `/model` displayed only global `config.edn` `:model` and `/model <provider/name>` updated `config.edn` without updating the session override.
2. **Missing argument aliases & single-map array wrapping (28 errors: 21× `read_file requires :path`, 7× `edit_file :edits must be a non-empty vector`):** `tool/common/param-aliases` lacked `:filename`/`:file_name`/`:fileName` → `:path` and `:files` → `:paths`, and `heal-one` did not wrap a single map `v` into `[v]` when the tool schema declares `"array"`.
3. **`run_workflow` friction (8 errors: 2× `Cannot call parallel with 1 arguments`, 6× `slurp`/`babashka.fs`):** Models naturally called `(parallel [thunk1 thunk2])` with 1 argument or reached for `slurp`/`babashka.fs` inside the sandbox without seeing the `t/*` SDK hint.

## 2. Decision

1. **`src/bb_agent/telegram_intake.clj` (`/model`):** Show the active per-session model override alongside the global default on bare `/model`, and update any existing per-session `:model` override in `session/save-metadata!` when switching via `/model <provider/name>`.
2. **`src/bb_agent/tool/common.clj` (`param-aliases`, `heal-one`):** Add `:filename`/`:file_name`/`:fileName` → `:path` and `:files` → `:paths` aliases, and wrap a single `map?` value into `[value]` when the declared schema type is `"array"`.
3. **`src/bb_agent/workflow.clj` (`make-parallel-fn`, `run-workflow!`):** Support 1-arg `(parallel thunks)` (invoking 0-arg fns concurrently), and append a concise `t/*` SDK hint when sandbox errors mention `slurp`, `spit`, or `babashka.fs`.

## 3. Verification Plan
- **Unit suite:** Add regression tests in `test/bb_agent/workflow_mechanics_test.clj` and `test/bb_agent/tool_name_heal_test.clj` (or `e2e/telegram_commands_test.clj`).
- **Chaos probe:** Add `:rsi-topic-wart-fixes-model-override-heal-and-workflow-parallel` in `src/bb_agent/chaos_probes_v196.clj` (`274/274`).
