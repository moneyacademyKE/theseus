# ADR 0282 — Separate File-Write Tools from `shell` Recon, Catch Promised-Write Narration, & Action-Forcing Reasoning-Stall Nudge (`v2.80.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.80.0`

## Context

In 6-way parallel dogfooding of `theseus v2.79.0`, three workers ended cleanly with exit 0 and **0 file writes** after reconnaissance:
1. `turn_integrity/mutating-tools` included `"shell"`, so a single `shell` `ls`/`grep`/`cat` call marked the turn as "mutated" and completely disabled `narration-without-mutation?`.
2. Worker 3 narrated `"Converging now — writing namespace.blood ... in one call"` without emitting a tool call, slipping past `fake-done-claim-re` and `imperative-edit-re` (which lacked `port`/`transpile` and file-extension targets).
3. Workers 1 and 2 hit reasoning-only blank replies after recon and received a generic nudge instead of an explicit `write_file`/`edit_file` directive.

## Decision

1. Narrow `turn_integrity/mutating-tools` to `#{"write_file" "edit_file" "clj_edit" "run_workflow"}` (removing `shell` and retired `launch_goal`).
2. Expand `imperative-edit-re` and `fake-done-claim-re` in `src/bb_agent/turn_integrity.clj` to catch `port`/`transpile` prompts and promised-write narration without tool calls.
3. In `src/bb_agent/core.clj`, when a reasoning-only blank reply occurs on an implementation prompt with 0 file edits, inject an action-forcing nudge to emit `write_file`/`edit_file` with `:verify_cmd` immediately.
