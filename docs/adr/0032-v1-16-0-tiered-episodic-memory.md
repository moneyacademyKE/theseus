# ADR 0032: Tiered Episodic Memory & Decay-Aware Recall (`v1.16.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Flat memory stores lose critical invariants under volume while failing to decay stale session trivia or track superseded facts.

## Decision

Add `src/bb_agent/episodic.clj` (zero new dependencies) backed by atomic file-locked `state/episodic.edn`:
- Three memory tiers: `:core` (infinite half-life invariants, packed first), `:working` (7-day half-life), and `:archival` (30-day half-life).
- Content-hash deduplication boosting `:access-count`, tag extraction, `:superseded-by` linking, and unforced-delete protection on pinned memories.
- Ebbinghaus decay + frequency + lexical recall ranking (`recall`), budget-constrained `pack-context`, `archive-stale!`, `promote!`, and `distill-turn`.
- Wired `/remember`, `/recall`, `/forget` (Telegram & Web Deck), `GET /api/episodic`, `POST /api/episodic`, and `bb episodic`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 178/178 suites named & required, 0 never-run.
- `bb-agent.episodic-test`: 2 tests, 15 assertions, 0 failures, 0 errors.
