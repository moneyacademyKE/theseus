# ADR 0273 — Hard-Task Tool-Call Hillclimb: Smart Turn-0 Prefetch & Create+Edit Batch `edit_file` (`v2.71.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.71.0`

## Context

After `v2.70.0` achieved a 5.25× reduction on the 5-task mini benchmark (`42 → 8` calls), a harder 12-file multi-module benchmark (`scripts/hillclimb_hard.clj`: 3-bug hunt, 4-file rename, new module + API wiring + test creation, multi-pattern FIXME/BUG sweep, 9-file architecture audit) still required **27 tool calls** (`mean = 5.40`, `3` errors) on `v2.70.0`:

1. `prefetch.clj` only matched literal filenames with extensions (`foo.clj`), returning `nil` for directory mentions (`src/shop/`), Clojure namespaces (`shop.money`), and sibling `test/` files — forcing 2–5 recon calls per task.
2. `edit_file {:files [...]}` could only edit existing files, forcing new-module tasks (`H3`) into 9 separate `write_file` / `edit_file` / `shell` calls.

## Decision

1. **Smart Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):** Resolve directory mentions (`src/`, `src/foo/` via `file-seq`), Clojure namespace mentions (`foo.bar` → `src/foo/bar.clj` / `test/foo/bar.clj`), compact workspace file trees, and sibling `src/` + `test/` files for small repos (`<= 12` source files, bounded at `12` files / `12 KB`, zero overhead on ordinary chat).
2. **Create + Edit + Verify in One Call (`src/bb_agent/tool/file_edit.clj`, `src/bb_agent/workspace_tool_schemas.clj`):** Allow `{:path ... :content "..."}` entries inside `edit_file {:files [...] :verify_cmd "..."}` so creating new modules/tests, editing callers, and running verification happen in a single tool call.
3. **Updated `:hybrid` Prompt (`src/bb_agent/workflow_helpers.clj`):** Direct the model to consume `## TURN-0 PREFETCH` without re-reading full files and to combine file creation + edits + `:verify_cmd` in one `edit_file {:files}` call.

## Consequences

- On the 12-file Hard Benchmark (`opencrabs/combo`), tool calls dropped **27 → 7** (**3.86× further reduction** on top of `v2.70.0`'s 5.25×, `mean 5.40 → 1.40`), errors dropped **3 → 0**, pass rate stayed **5/5 (100%)**, with `H1=1`, `H2=1`, `H3=2`, `H4=3`, and `H5=0` tool calls (`55.9s → 9.2s`).
- Zero new dependencies; all touched files `<500 LOC`.
