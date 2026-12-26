# ADR 0279 — Turn-0 Prefetch Read-State Seeding, `edit_file :files` `:text` Alias, & CLI Failure Details (`v2.77.0`)

- **Date:** 2026-12-26
- **Status:** Accepted
- **Version:** `v2.77.0`

## Context

Dogfooding `theseus v2.76.0` on `bloodunison` exposed three friction bugs that wasted tool calls and hid diagnostics:

1. **False `write_file` refusal on Turn-0 prefetched files:** `prefetch.clj` showed full files (`101/101 lines`) on Turn 0 and instructed the model not to re-read them, but never called `file-io/mark-fully-read!`, causing `write_file` to refuse overwrites until the model burned a redundant `read_file` call.
2. **`edit_file :files` `:text` rejection:** Batch entries passed `{:path p :text "..."}` instead of `:content` and errored.
3. **Opaque CLI provider errors:** `cli_agent.clj` printed `"Error: All providers in fallback chain failed"` without surfacing `(:failures (ex-data e))`.

## Decision

1. Add 3-arity `prefetch/prefetch-block [prompt cwd session-id]`, wire `id` from `core.clj`, and call `file-io/mark-fully-read!` when a prefetched file is shown in full (`shown == total`).
2. Normalize `:text` → `:content` in `file-edit/edit-files-batch!`.
3. Append per-provider `:failures` details from `ex-data` in `cli_agent/run-prompt!`.
