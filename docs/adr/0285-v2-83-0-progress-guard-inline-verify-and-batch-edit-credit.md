# ADR 0285 — Credit Inline `:verify_cmd`, `shell` `check|build`, & Batch `edit_file :files` in `progress_guard` (`v2.83.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.83.0`

## Context

Session traces of multi-round compiler-iteration turns using `edit_file` / `write_file` with inline `:verify_cmd` showed `progress_guard/observe-round` firing false `:same-file-edit-churn` and `:stagnant-clock` halts (`:turn/ok false`) even on the exact round whose inline `:verify_cmd` returned `{:verify {:ok? true :exit/code 0}}`! Root causes in `src/bb_agent/progress_guard.clj`:

1. `verification-passed?` only checked `run_workflow`, `repl_eval :action "test"`, and `shell` commands matching `test|lint|certify|chaos|verify|anti-slop` — it never checked inline `:verify {:ok? true}` returned by `write_file`/`edit_file`/`clj_edit`/`:verify_cmd`, nor `shell` `check` or `build` commands.
2. `edit-path` only extracted single-file `:path`/`:file_path`/`:filename`/`:file`, returning `nil` for batched `edit_file {:files [{:path ...} ...]}` calls so batch mutations never credited `productive-mutation?` or tracked per-file counts.

## Decision

Update `src/bb_agent/progress_guard.clj` at the single seam:
1. Add `inline-verify-passed?` checking `(true? (get-in res [:verify :ok?]))` (and nested `:result :verify :ok?`) for all `edit-tools`, resetting `:file-edits` and `:last-progress-ms` on passing inline `:verify_cmd`.
2. Extend `shell` verification detection regex with `check|build`.
3. Replace `edit-path` with `edit-paths` covering both single-file and batched `:files` edits.
