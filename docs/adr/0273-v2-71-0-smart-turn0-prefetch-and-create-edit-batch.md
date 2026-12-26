# ADR 0273 — Turn-0 Directory/Namespace Prefetch & Create+Edit Batch `edit_file` (`v2.71.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.71.0`

## Context

1. `prefetch.clj` only matched literal filenames with extensions, skipping directory mentions (`src/foo/`), Clojure namespaces (`foo.bar`), and sibling test files.
2. `edit_file {:files [...]}` could only edit existing files, requiring separate `write_file` calls when creating new modules alongside edits.

## Decision

1. Extend `prefetch.clj` to resolve directory mentions (`file-seq`), Clojure namespace mentions, compact workspace file trees, and sibling `src/` + `test/` files in small repos (bounded at 12 files / `12 KB`, zero overhead on ordinary chat).
2. Allow `{:path ... :content "..."}` entries inside `edit_file {:files [...] :verify_cmd "..."}` (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`).
