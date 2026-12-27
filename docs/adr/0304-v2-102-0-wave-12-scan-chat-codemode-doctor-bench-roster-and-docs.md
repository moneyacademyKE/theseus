# ADR 0304 — Wave 12: Full `blood-session-scan` Surface Wiring (`/blood scan`, Code Mode, Doctor, Bench), Roster & Docs (`v2.102.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.102.0`

## Context

`v2.101.0` shipped the native Blood `blood-session-scan` kernel (`263 KB`, `137.49 ms` across `56.46 MB` / `348` files) and `bb blood:scan`, plus CLI `--new` isolation. To give operators and Code Mode scripts uniform access across every surface — and keep `unit_runner.clj` and `docs/BLOOD_HYBRID.md` current — `blood-session-scan` needed `/blood scan`, `scan-sessions!`, opt-in doctor & bench probes, and roster registration.

## Decision

Built via a 6-worker max-parallel **`theseus v2.101.0 --new`** swarm (dogfooding `cli-ephemeral-<12-hex>` isolation across all 6 lanes, 5/6 completed in `28s`–`5m08s`; Worker 3's `:include-scan?` probe completed directly after a 600s stall):

1. **`/blood scan [path]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_scan_test.clj`):** Parses `:scan`, resolves explicit path > `:scan-path` > `(str (config/home) "/state/sessions")`, renders `blood-session-scan/format-summary` inside `safe`.
2. **Code Mode `scan-sessions!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_scan_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Wrapped in `safely`, exposed via single-source `helper-entries` (`16` helpers).
3. **Doctor `:include-scan?` probe (`src/bb_agent/blood_doctor.clj`, `test/bb_agent/blood_doctor_scan_test.clj`):** Opt-in fourth probe (`blood-session-scan version`) under a bounded 5s timeout, keeping default 3-probe `doctor!` 100% unchanged.
4. **Bench `bench-session-scan!` & `:include-scan?` (`src/bb_agent/blood_bench.clj`, `test/bb_agent/blood_bench_scan_test.clj`):** Cold-start benchmark for `blood-session-scan --version`, opt-in 4th row in `compare-hybrid!`, widened label column to `%-18s`.
5. **Test roster (`test/bb_agent/unit_runner.clj`):** Registered `blood-session-scan-test`, `cli-agent-isolate-test`, `blood-chat-repl-cmd-test`, and `blood-doctor-baseline-test` (`bb test-roster`: `338` named / `338` required, `0` ghosts, `0` unparsed).
6. **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.101.0` / ADR `0303` (new §10 `blood-session-scan` and §11 CLI `--new` isolation).

## Verification

- `bb lint` on all 10 modified/new Wave 12 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- All Wave 12 + E2E suites (`10` namespaces) → `162` tests, `794` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.102.0`.
