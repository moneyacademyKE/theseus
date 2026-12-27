# ADR 0281 — Deep Turn-0 Prefetch (450 LOC), Top-Level `edit_file :content` Create, & Round-10 Hard Recon Guard (`v2.79.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.79.0`

## Context

Parallel dogfooding of `theseus v2.78.0` across 10+ multi-file porting sessions surfaced three repeatable tool-call multipliers:

1. **180-line Turn-0 truncation:** Source specs between 200 and 450 LOC (`parser.gleam`, `formatter.gleam`, `namespace.gleam`, `evidence.gleam`, `transcript.gleam`) were truncated at line 180 on Turn 0, forcing 2–3 extra `read_file` rounds to inspect their tails.
2. **Top-level `edit_file` create rejection:** Calling `edit_file {:path "new.blood" :content "..."}` (without `:files [...]`) failed with `File not found`, wasting a round to switch to `write_file`.
3. **Late-turn recon drift:** `recon-paralysis-nudge` only fired at rounds 3 and 6; turns that continued probing past round 6 received no further nudge before hitting the clock guard.

## Decision

1. Raise `max-lines-per-file` to `450` and `max-block-chars` to `48000` in `src/bb_agent/prefetch.clj`.
2. Route top-level `edit_file {:path :content|:text}` (when `:old_text`/`:edits` are absent) through `write-batch-entry!` + `:verify_cmd` in `src/bb_agent/tool/file_edit.clj`.
3. Escalate `recon-paralysis-nudge` in `src/bb_agent/core.clj` to fire at rounds `3`, `6`, and `10` with a hard-stop directive at round 10.
