# ADR 0300 — Wave 9: 23/23 Blood Roster, Live Subprocess Smoke Tests, Doctor Baseline Status & Docs (`v2.98.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.98.0`

## Context

After `v2.97.0`, the three Wave 8 Blood test suites were not yet registered in `test/bb_agent/unit_runner.clj`, `docs/BLOOD_HYBRID.md` lagged behind Wave 8, neither `bb blood:watch` nor `bb blood:sync` had a live subprocess smoke test, `/blood repl` meta-commands were undocumented in `usage-text`, and `blood_doctor.clj` did not surface latency-baseline presence.

## Decision

Built via a 6-worker max-parallel **`theseus v2.97.0`** swarm with 100% disjoint file ownership:

1. **Test roster closure (`test/bb_agent/unit_runner.clj`):** Registered `blood-tasks-wire-test`, `blood-chat-watch-test`, and `blood-codemode-watch-test` — all **23/23** prior Blood suites are now rostered (`329/335` on disk, `0` ghosts, `0` unparsed).
2. **Docs sync (`docs/BLOOD_HYBRID.md`):** Added the `watch!` row to Code Mode helpers, documented `/blood watch [--save]`, `bb blood:sync`, and `bb blood:watch`, updated the suite count table (`23` suites / `360` tests / `1,993` assertions), and updated the ADR map through `0299` (removing stale `0291`–`0292` missing notes).
3. **Live `bb blood:watch` smoke test (`test/bb_agent/blood_watch_live_test.clj`):** Exercises `--save --n 2` and check against a temp `BLOOD_BENCH_BASELINE`, verifying EDN shape, verdict branching, and baseline immutability (`3` tests / `24` assertions).
4. **Live `bb blood:sync` smoke test (`test/bb_agent/blood_sync_live_test.clj`):** Exercises dry-run against a temp EDN file, byte-identity, missing-binary prose, stubbed `list`-only invariant, and `--help` (`6` tests / `19` assertions).
5. **Chat `/blood repl` meta-command docs & tests (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_repl_cmd_test.clj`):** Documented `:defs`, `:reset`, `:vm`, `:native`, `:help` in `usage-text` and verified routing + session atom updates (`7` tests / `65` assertions new; `56` / `208` across all 4 chat suites).
6. **Doctor baseline presence (`src/bb_agent/blood_doctor.clj`, `test/bb_agent/blood_doctor_baseline_test.clj`):** Added opt-in `:baseline?` / `baseline-status` (`stat`, never parse, never enters `:checks` or fails `doctor!`) and `BLOOD_BENCH_BASELINE` resolution (`22` tests / `95` assertions new; `50` / `215` across both doctor suites).

## Known Open Thread

`BLOOD_BENCH_BASELINE` env-var resolution is implemented in `bb.edn` and `blood_doctor.clj`, while `blood_chat.clj` still uses its own `~/.theseus/blood_bench_baseline.edn` default unless `:baseline` is passed explicitly. Consolidating that helper into `blood_health_watch.clj` is a clean follow-up.

## Verification

- `bb lint` on all modified/new Wave 9 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `bb test-roster` → `329` named / `329` required, `0` ghosts, `0` run-but-not-required, `0` unparsed.
- `bb certify` → run at release time for `v2.98.0`.
