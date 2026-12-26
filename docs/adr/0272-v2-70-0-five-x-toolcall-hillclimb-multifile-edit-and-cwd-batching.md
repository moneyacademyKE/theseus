# ADR 0272 — Multi-File `edit_file {:files}`, Full `:cwd` Batch Resolution, & `:hybrid` Prompt (`v2.70.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.70.0`

## Context

Three friction points inflated tool-call counts in `:tools/mode :hybrid`:
1. `tool.clj` only resolved relative `[:tool/args :path]` against `:cwd`, ignoring `:paths` (batch `read_file`), `:edits` (`clj_edit op=tx`), `:files`, missing `:path` on `search`/`list_files`, and failing to pass `:cwd` into `edit_file`'s inline `:verify_cmd`.
2. `:hybrid` shared `:codemode`'s prompt block and did not state the active `:cwd`.
3. `edit_file` only modified one file per call.

## Decision

1. Resolve relative paths against `:cwd` across `:path`, `:paths`, `:edits`, `:files`, default missing `search`/`list_files` `:path` to `cwd`, and pass `:cwd` to file tools (`src/bb_agent/tool.clj`).
2. Add multi-file batch support (`:files [...]`) with a single workspace-root `:verify_cmd` to `edit_file` (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`).
3. Give `:hybrid` a dedicated prompt block stating active `cwd` and compound-workhorse usage (`src/bb_agent/workflow_helpers.clj`).
