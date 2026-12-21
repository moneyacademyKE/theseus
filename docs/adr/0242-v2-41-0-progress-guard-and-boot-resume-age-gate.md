# ADR 0242 — v2.41.0 Progress-Aware Anti-Runaway Watchdog & Boot Resume Age Gate

- **Status:** Accepted
- **Date:** 2026-12-21
- **Release:** `v2.41.0`

## Context
Wall-clock timeouts and round caps are blunt backstops that let thrashing turns burn 15 minutes of tokens before aborting without a summary. Two live Telegram incidents (`tiktok` 1h 47m after `boot plan auto-resume`, `RotaryNairobiS` 51m / ~200 rounds editing one lint-clean file) showed the true defect class is **zero-progress churn**: repeated same-file edits without verification, rolling distinct syntax errors that evade identical-signature `doom-loop`, stagnant active plans, and stale boot plan resurrections.

## Decision
1. Add pure `bb-agent.progress-guard` tracking same-file edit churn (nudge+escalate at 6, synthesize at 10; resets on passing test or plan advance), rolling error-ratio/syntax-thrash (5 consecutive `clj_edit`/`repl_eval` errors or `>=60%` errors over 10 calls), and stagnant active plans (nudge at 25 rounds, synthesize at 40).
2. Wire `progress-guard` into `bb-agent.core/run-turn!`, routing both `:synthesize` verdicts and `:max-turn-ms` timeouts through 1-round graceful final synthesis when `:graceful-max-rounds? true`.
3. Age-gate `bb-agent.telegram-lifecycle/collect-resumable-plan-turns` to plans active within 10 minutes (`default-boot-plan-resume-max-age-ms`) so restarts never resurrect stale plans into background spins.

## Verification
- `bb lint`: 0 errors, 0 warnings · `bb test-roster`: 293/293 · `bb anti-slop src/bb_agent/progress_guard.clj`: 0/100
- `bb-agent.progress-guard-test` + `e2e.loop-guard-test` + `bb test:fast`: 0 failures, 0 errors
- `bb certify`: **100/100 Grade A+**, Certified: YES (`278/278` chaos probes)
