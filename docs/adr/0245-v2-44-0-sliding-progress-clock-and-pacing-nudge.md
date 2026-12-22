# ADR 0245: Sliding No-Progress Clock & Finish-Up Pacing Nudge Replacing Fixed Wall-Clock Default (`v2.44.0`)

- **Status:** Accepted
- **Date:** 2026-12-22
- **Release:** `v2.44.0`
- **Supersedes (default behavior):** Fixed 15-minute `default-max-turn-ms` from ADR 0242

## Context

Forensic review of `telegram--1005900454733.edn` (**Insta**) showed that a fixed 15-minute `:max-turn-ms` guillotine killed 5 of 6 healthy turns (`4–7%` error rate, 43–53 tools) — including Turn 9, which had already delivered the Reel and passed all 12 tests + lint + certify, 3 seconds before marking its final plan step done. On a reasoning model averaging ~18s per round, 15 minutes is only ~50 rounds, so a fixed wall-clock limit **complects elapsed time with lack of progress** and causes multi-turn restart thrash.

## Decision

1. **Disable fixed `:max-turn-ms` by default (`src/bb_agent/core.clj`, `config.edn`):**
   - Set `default-max-turn-ms` to `nil` (opt-in only for crons/tests/callers that explicitly pass `:max-turn-ms`; all `v2.42.0` propagation & clamping remains intact when set).
   - Removed `:max-turn-ms 900000` from live `/Users/moe/theseus/config.edn`.
2. **Add a Sliding No-Progress Clock (`:max-stagnant-ms`, default 8 min) in `src/bb_agent/progress_guard.clj`:**
   - Tracks `:last-progress-ms`, resetting on every verified milestone: passing test/verify (`repl_eval` test or `shell` test/lint/certify), `plan` advance (`complete`/`skip`/`init`/`verify_all`), successful file delivery (`telegram_send_file`/`web_send_file`), or non-churn file edit (`<= 3` consecutive edits to the same path).
   - Halts with graceful synthesis (`:reason :stagnant-clock`) only when 8 full minutes pass with zero verified progress.
3. **Add a One-Shot Finish-Up Pacing Nudge (`:pacing-nudge-ms`, default 10 min) in `src/bb_agent/progress_guard.clj`:**
   - Fires at most once per turn at 10 minutes elapsed (`:reason :pacing-nudge`, `:escalate? false`), nudging the model to stop exploratory side-quests, batch remaining checks, and finish + verify the active deliverable.
4. **Register `:max-stagnant-ms` and `:pacing-nudge-ms` in `src/bb_agent/doctor.clj` `known-config-keys`.**

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `13/13 [OK]` (`exit=0`)
- `bb anti-slop src/bb_agent/progress_guard.clj`: `0 findings, score 0/100` (`exit=0`)
- `bb-agent.progress-guard-test`: `Ran 9 tests containing 42 assertions. 0 failures, 0 errors.` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, `Certified: YES` (`exit=0`)
