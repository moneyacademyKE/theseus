# ADR 0275 — Inline `write_file :verify_cmd` & Extended Prefetch File Types (`v2.73.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.73.0`

## Context

`write_file` lacked the inline `:verify_cmd` and `:file` path alias already supported by `edit_file`, and `prefetch.clj` did not include `.gleam` or `.blood` source extensions.

## Decision

1. Add optional `:verify_cmd` (executed inline in `cwd`) and `:file` path fallback to `write_file!` (`src/bb_agent/tool/file_io.clj`, `src/bb_agent/workspace_tool_schemas.clj`).
2. Add `.gleam` and `.blood` to `path-token-re` and `text-exts` in `src/bb_agent/prefetch.clj`.
