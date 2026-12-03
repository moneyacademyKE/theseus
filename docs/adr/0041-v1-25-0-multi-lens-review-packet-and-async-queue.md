# ADR 0041: Multi-Lens Code Review Packet & Async Review Queue (`v1.25.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

When autonomous workers run asynchronously, human engineering bandwidth shifts to reviewing patches quickly. Raw git diffs lack structured signal prioritization; a deterministic multi-lens review packet + async queue surfaces risk before merge.

## Decision

1. **5-Lens Diff Analyzer (`src/bb_agent/review_queue.clj`):**
   - `parse-unified-diff` extracts added/removed hunks per file and evaluates `:anti-slop`, `:security` (secret leak scan), `:complexity`, `:test-coverage` (`src/` without matching `test/` edits), and `:correctness` (`.bak` artifacts, merge-conflict markers).
   - Computes weighted risk score (`0–100`) and verdict (`:approve`, `:review-carefully`, `:request-changes`).
2. **Atomic File-Locked Async Queue (`state/review-queue.edn`):**
   - `enqueue!`, `list-queue`, `get-packet`, `approve!`, `reject!`, `comment!`, and `queue-stats`.
   - Wired `bb review` CLI (`bb.edn`), `/review` chat command (`telegram_intake.clj`), and `GET/POST /api/reviews` (`web_routes.clj`, `web.clj`).

## Verification

- Red/Green TDD (`bb-agent.review-queue-test`): 2 tests, 16 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/review_queue.clj test/bb_agent/review_queue_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 186/186, 0 never-run; `bb test:fast`: exit 0.
