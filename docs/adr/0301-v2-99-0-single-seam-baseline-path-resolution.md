# ADR 0301 — Single-Seam `BLOOD_BENCH_BASELINE` Resolution (`v2.99.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.99.0`

## Context

Wave 9 surfaced a classic duplication defect: `BLOOD_BENCH_BASELINE` resolution lived separately in `bb.edn` (`blood:watch`) and `src/bb_agent/blood_doctor.clj`, while `src/bb_agent/blood_chat.clj` (`/blood watch`) ignored the env var entirely and fell back to its own `~/.theseus/blood_bench_baseline.edn` literal.

## Decision

Move `baseline-env-var`, `baseline-relative-path`, `default-baseline-path`, and `resolve-baseline-path` (precedence: `:baseline-path` / `:baseline` > `$BLOOD_BENCH_BASELINE` > `~/.theseus/blood_bench_baseline.edn`, blank treated as unset) into `src/bb_agent/blood_health_watch.clj` — the module that owns the baseline format — and delegate all three callers to it:

1. `src/bb_agent/blood_doctor.clj`: re-exports the constants and delegates `default-baseline-path` and `resolve-baseline-path` (zero breaking change).
2. `src/bb_agent/blood_chat.clj`: `watch-baseline-path` calls `(watch/resolve-baseline-path opts)`.
3. `bb.edn`: `blood:watch` calls `(watch/resolve-baseline-path)`.
4. `test/bb_agent/blood_health_watch_test.clj`: adds `resolve-baseline-path-precedence` covering all four precedence levels and blank overrides.

## Verification

- `bb lint` on all 4 modified Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `blood-health-watch-test` + `blood-doctor-test` + `blood-doctor-baseline-test` + `blood-chat-watch-test` + `blood-tasks-wire-test` + `blood-hybrid-e2e-test` → `126` tests, `663` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.99.0`.
