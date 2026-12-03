# ADR 0031: Cumulative Diff Sandbox & Time-Travel Checkpoints (`v1.15.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Autonomous multi-turn sessions can drift across several files; operators need Plandex-style cumulative diff inspection, risk scoring, selective single-file rollback, and reversible `/undo`.

## Decision

Add `src/bb_agent/time_travel.clj` atop `bb-agent.checkpoints` (zero new dependencies):
- File-locked session timelines (`state/timelines/<sid>.edn`) with sequential `step-N` IDs and `prune-checkpoints!` retention GC.
- Cumulative unified diff stats + risk scorer (`parse-diff-stats`, `score-diff-risk`), `file-diff`, and `preview-restore`.
- Path-traversal-safe `restore-file!` and full `restore-step!`, each taking an automatic pre-undo safety snapshot first so `/undo` is itself reversible.
- Wired `/checkpoints`, `/diff [step]`, `/undo [step]` across Telegram & Web Deck + `GET /api/checkpoints` & owner-only `POST /api/checkpoints/restore`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 177/177 suites named & required, 0 never-run.
- `bb-agent.time-travel-test`: 2 tests, 21 assertions, 0 failures, 0 errors.
