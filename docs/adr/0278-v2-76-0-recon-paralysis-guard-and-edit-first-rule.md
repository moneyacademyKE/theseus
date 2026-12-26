# ADR 0278 — Recon-Paralysis Guard & Edit-First Hybrid Rule (`v2.76.0`)

- **Date:** 2026-12-26
- **Status:** Accepted
- **Version:** `v2.76.0`

## Context

Even with full Turn-0 prefetch and auto-loaded skills (`v2.75.0`), a live run on an unfamiliar compiler toolchain burned 19 rounds and 10 minutes probing syntax in a `/tmp/bloodprobe` scratch directory before ever emitting a single `edit_file` call, triggering `:stagnant-clock` with 0 edits.

## Decision

1. Add `recon-paralysis-nudge` in `src/bb_agent/core.clj`: at rounds 3 and 6 of an implementation turn with 0 mutations (`edit_file`/`write_file`/`run_workflow`), inject a direct nudge to stop speculative probing and emit a batched `edit_file {:files [...] :verify_cmd "..."}` call immediately.
2. Add Rule 7 (**Edit-First, Never Scratch-Probe**) to `HYBRID MINIMAL-CALL MODE` in `src/bb_agent/workflow_helpers.clj`.

## Consequences

- Breaks speculative scratch-probe loops by Round 3 without interfering with read-only audit/explain turns.
- Turns compiler diagnostics into a fast 1–2 round edit-verify loop instead of 19 rounds of shell probes.
