# ADR 0326 — Blood Fallback Honesty, Faster Coordinates, Nested Param Healing & 100% Roster Closure (`v2.134.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.134.0`)
- **Context:** Ten verified fixes landed on `main` after `v2.133.0` (`319081a..4f8a30b`), two test suites (`blood-bin-test`, `blood-rivals-test`) remained unrostered, and `bd-5bdc` tracked rebuilding and deploying a fresh guard-aware standalone binary.

## Decision

Cut and deploy **`v2.134.0`**:
1. Ship all 10 post-`v2.133.0` fixes (nested param-alias healing, non-blank `repl_eval` errors, exception-safe `:run-state` cleanup, `.git`-pruned `coordinates` + single-walk `knowledge guards`, native `bb stats` default, multi-root `blood-coords`, honest Blood fallbacks).
2. Register `bb-agent.blood-bin-test` and `bb-agent.blood-rivals-test` in `test/bb_agent/unit_runner.clj` (`404/404` rostered, `0` never-run, `0` ghosts).
3. Rebuild and atomically deploy `/Users/moe/.local/bin/theseus` (`v2.134.0`) and restart `com.theseus.telegram`, closing `bd-5bdc`.

## Verification

- `bb lint` (`0/0`), `bb test-roster` (`404/404`, `0` never-run), `bb test:fast` PASS, `bb doctor` `:docs-drift` `[OK]`, `bb certify` **`100/100 (Grade A+)`**.
