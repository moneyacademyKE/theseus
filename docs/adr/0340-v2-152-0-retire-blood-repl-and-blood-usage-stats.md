# ADR 0340 — Retire Legacy `blood_repl` (Consolidated onto Marrow) & Dead `blood_usage_stats` (`v2.152.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.152.0`)
- **Context:** Completing Wave 2 of the fallback-component audit (`fallback_components_gap_analysis_2026_12_31.md`): (1) legacy `blood_repl.clj` + `blood_repl_history.clj` (`440` LOC, `~400 ms` temp-dir `blood eval`) was superseded by persistent warm Marrow (`blood_marrow*.clj`, `0.08 ms` warm eval, nREPL TCP, `:doc`/`:where`/`:callers`/`:break`), and (2) `blood_usage_stats.clj` (`209` LOC) plus its tool/schema/chat/codemode/doctor/bench hooks were dead after usage monitoring was retired as a nongoal in ADR 0335.

## Decision

1. **Pick Marrow, retire legacy `blood_repl`:** Delete `src/bb_agent/blood_repl.clj`, `src/bb_agent/blood_repl_history.clj`, and their 3 test files (`blood_repl_test.clj`, `blood_repl_history_test.clj`, `blood_repl_cli_test.clj`). Simplify `bb blood:repl` in `bb.edn` to delegate directly to `bb-agent.blood-marrow/exec!`, route `/blood repl` in `blood_chat.clj` & `telegram_intake.clj` through `blood_marrow_session/eval!`, and remove `brepl-eval!` from `blood_codemode.clj` (`marrow-eval!` is the single Code Mode Blood REPL helper).
2. **Retire dead `blood_usage_stats`:** Delete `src/bb_agent/blood_usage_stats.clj` and `test/bb_agent/blood_usage_stats_test.clj`; remove `blood_usage_stats` from `tool/blood.clj`, `tool/blood_schema.clj`, `flow_orb.clj`, `blood_chat.clj`, `blood_codemode.clj`, `blood_doctor.clj`, `blood_bench.clj`, `blood_health_watch.clj`, and `bb.edn`.

## Verification

- Combined 7 Blood suites (`blood-codemode-test`, `blood-fastpath-wiring-test`, `blood-hybrid-e2e-test`, `blood-chat-test`, `blood-marrow-wire-test`, `tool-blood-tier1-test`, `blood-nine-kernel-parity-test`): `0 failures, 0 errors`.
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `427/427` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
- `bb certify` (`v2.152.0`): **`100/100 (Grade A+)`**.
