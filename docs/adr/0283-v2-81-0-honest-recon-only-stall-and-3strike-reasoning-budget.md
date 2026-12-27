# ADR 0283 — Honest Recon-Only Stall Failure & 3-Strike Action-Forcing Reasoning Budget (`v2.81.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.81.0`

## Context

In Wave 1's 8-way parallel dogfooding, 3 workers produced 2 blank reasoning-only replies after recon-only `shell`/`read_file` calls and exited `0` with `:turn/ok true` and a synthesized `"Completed actions: - Ran ls -la..."` receipt — masking 0-edit failures as successes.

## Decision

1. Raise `default-reasoning-nudge-threshold` in `src/bb_agent/core.clj` from `2` to `3` so models receive two action-forcing `write_file`/`edit_file` nudges before giving up.
2. When `streak >= rthreshold` on an implementation prompt with 0 file-write tools succeeded, bypass `ti/synthesize-silent-receipt` and return `:turn/ok false` with an honest recon-only stall message.
