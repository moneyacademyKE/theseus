# ADR 0299 — Wave 8: ADRs `0291`–`0292`, `blood:sync`/`blood:watch`, Test Roster, Watch Surfaces & Docs (`v2.97.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.97.0`

## Context

After `v2.96.0`, ADRs `0291`–`0292` still lacked files on disk, `blood_sync_cli.clj` and `blood_health_watch.clj` lacked `bb.edn` task wrappers and `/blood` + Code Mode entry points, the 20 existing Blood test suites were invisible to `test/bb_agent/unit_runner.clj` / `bb test-roster`, and `docs/BLOOD_HYBRID.md` lagged behind Waves 6–7.

## Decision

Built via a 6-worker max-parallel **`theseus v2.96.0`** swarm with 100% disjoint file ownership:

1. **Backfilled ADRs `0291` & `0292`:** Format-locked to `0293`–`0298`, zero invented SHAs, every claim traced to live source lines, and all 30 tests / 163 assertions re-verified.
2. **Babashka tasks `blood:sync` & `blood:watch` (`bb.edn`, `test/bb_agent/blood_tasks_wire_test.clj`):** Removed temporary `__probe_args`, fixed missing `apply` on `sync-cli/-main *command-line-args*`, and fixed `(apply run-bb ...)` in the wire test plus the `test:e2e:all` anchor string.
3. **Test roster registration (`test/bb_agent/unit_runner.clj`):** Registered all 20 Blood test suites (40 insertions, 0 deletions); `bb test-roster` now reports `326/332` suites registered, `0` ghosts, `0` unparsed.
4. **Docs refresh (`docs/BLOOD_HYBRID.md`, `docs/INDEX.md`):** Updated `docs/BLOOD_HYBRID.md` with Waves 6–7 (`+190/-11` lines); linked ADRs `0291`, `0292`, `0298`, and `0299` in `docs/INDEX.md`.
5. **Chat `/blood watch [--save]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_watch_test.clj`):** Delegates to `blood-health-watch` (save baseline or check drift against `~/.theseus/blood_bench_baseline.edn`), phone-readable output, exception-safe.
6. **Code Mode `watch!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_watch_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Wrapped in `safely` and exposed via single-source `helper-entries`.

## Verification

- `bb lint` on all modified/new Wave 8 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `bb-agent.blood-tasks-wire-test` → `13` tests, `39` assertions, `0` failures, `0` errors.
- `bb-agent.blood-codemode-test` + `sync` + `watch` → `26` tests, `155` assertions, `0` failures, `0` errors.
- `bb-agent.blood-chat-test` + `sync` + `watch` → `49` tests, `143` assertions, `0` failures, `0` errors.
- All 20 registered Blood suites via `unit_runner` → `327` tests, `1880` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.97.0`.
