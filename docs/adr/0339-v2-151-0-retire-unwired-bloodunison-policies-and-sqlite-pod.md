# ADR 0339 — Retire Unwired BloodUnison Policy Shadows & `go-sqlite3` Pod (`v2.151.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.151.0`)
- **Context:** A full fallback-component audit across `src/bb_agent/` (`11,021` LOC across 42 Blood + storage modules) found two major redundant subsystems: (1) four BloodUnison policy shadow wrappers (`blood_unison_{policies,guards,progress,routing}.clj`, `2,112` LOC + 4 test suites) with **zero** production callers (`1.33 ms` IPC vs `0.01 ms` native Clojure originals), and (2) `:sqlite` in `memory.clj`, the sole remaining caller of `org.babashka/go-sqlite3` after `store.clj` was deleted in `v2.147.0`, superseded by BloodDB `v0.9.0` (`theseus.bdb` + `libblooddb.dylib` FFI `0.055 ms/call`).

## Decision

1. **Pick Clojure originals, retire BloodUnison policy shadows:** Delete `src/bb_agent/blood_unison_{policies,guards,progress,routing}.clj` and their 4 test files (`-3,500+` LOC).
2. **Pick BloodDB (`:blooddb`) + thin `:edn` offline fallback, retire `:sqlite` & `org.babashka/go-sqlite3`:** Remove `:sqlite` from `memory.clj`, drop `org.babashka/go-sqlite3` from `bb.edn` and `certification.clj` (`grandfathered-pods`), and remove `pod-babashka-go-sqlite3` packaging/loading from `script/build-binary.sh`.

## Verification

- `e2e.phase6-test`, `bb-agent.robustness-17-test`, `bb-agent.elixir-steals-test`, `bb-agent.blood-db-test`: `0 failures, 0 errors`.
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `431/431` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
- `bb certify` (`v2.151.0`): **`100/100 (Grade A+)`**.
