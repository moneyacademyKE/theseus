# ADR 0289 — Refresh Session Read-State on `write_file` & `write_file {:append? true}` (`v2.87.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.87.0`

## Context

`write-batch-entry!` in `src/bb_agent/tool/file_edit.clj` refreshed `file_io/mark-fully-read!` after writing, but its sibling `write-file-unguarded` in `src/bb_agent/tool/file_io.clj` did not. Consequently, whenever an agent created or appended to a file via `write_file` / `write_file {:append? true}` and immediately followed up with `edit_file`, the stale-read guard saw a newer disk hash/mtime and refused the agent's own edit with `"file modified externally since last read"`.

## Decision

Call `(mark-fully-read! sid target (if append? (slurp (str target)) content))` in `write-file-unguarded` after writing/appending so subsequent `edit_file` calls immediately see the session's own write as fresh.
