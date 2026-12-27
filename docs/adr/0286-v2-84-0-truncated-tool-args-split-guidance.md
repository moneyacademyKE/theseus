# ADR 0286 — Actionable Split Guidance on Truncated Large-Payload Tool JSON (`v2.84.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.84.0`

## Context

When generating large (~500–800 LOC) files in a single `write_file` / `edit_file` tool call, upstream stream truncation produces `:tool/args-malformed? true`. Previously `src/bb_agent/tool.clj` returned `"Malformed JSON in tool arguments — retry this tool call with valid JSON."`, prompting the model to blindly resend the exact same oversized payload and hit truncation a second time.

## Decision

For large-payload tools (`write_file`, `edit_file`, `clj_edit`, `patch_file`, `run_workflow`), return explicit split guidance diagnosing stream truncation and instructing the model to write the first ~250 lines with `write_file` and append the remainder + tests via `write_file {:append? true}` or `edit_file`.
