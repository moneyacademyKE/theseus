# ADR 0307 — Wave 15: Full `blood-brain-search` Surface Parity, 100% Fast-Unit Roster Closure & Cleanup (`v2.105.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.105.0`

## Context

`v2.104.0` shipped the native Blood `blood-brain-search` kernel (`295 KB`, `66.47 ms` across `22 MB` / `307` brain markdown files) and `bb blood:brain`, leaving parity wiring across `/blood brain`, Code Mode `search-brain!`, optional tool `blood_brain_search`, doctor/bench `:include-brain?` probes, plus 9 remaining fast unit suites unrostered in `unit_runner.clj`, two 0-byte stray root files (`bb`, `ls`), and two uninitialized local native Blood kernel repos.

## Decision

Built via a 6-worker max-parallel **`theseus v2.104.0 --new`** swarm (100% disjoint file ownership):

1. **`/blood brain <query>` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_brain_test.clj`):** Parses `:brain`, resolves `:brain-dir` > `(str (config/home) "/brain")`, delegates to `blood-brain-search/search!` + `format-results` inside `safe` (`39` tests / `101` assertions across chat suites).
2. **Code Mode `search-brain!` (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_brain_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** 1/2/3-arity helper wrapped in `safely`, exposed via single-source `helper-entries` (`17` helpers; `13` tests / `106` assertions; `17`/`240` E2E; landed in `21766ad`).
3. **Live `blood_brain_search` optional tool (`src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`, `src/bb_agent/tools.clj`, `src/bb_agent/tool.clj`, `test/bb_agent/tool_blood_brain_test.clj`):** Wired into `tools/definitions`, `tools/optional-tools`, and `tool/handlers` (`33` tests / `171` assertions across brain + wiring + `e2e.tool-advertisement-test`).
4. **Doctor & Bench `:include-brain?` (`src/bb_agent/blood_doctor.clj`, `src/bb_agent/blood_bench.clj`, `test/bb_agent/blood_brain_ops_test.clj`):** Opt-in probe `"blood-brain-search version"` and `bench-brain-search!` / `:include-brain?` row, keeping default 3-row outputs unchanged (`75` tests / `275` assertions across ops + doctor + bench).
5. **100% fast-unit roster closure (`test/bb_agent/unit_runner.clj`):** Registered all 9 prior unrostered unit suites plus the 4 new Wave 15 suites (`bb test-roster`: `359` named / `359` required out of `361` on disk — leaving only the 2 live subprocess suites `blood-sync-live-test` and `blood-watch-live-test`; `0` ghosts, `0` unparsed).
6. **Docs & housekeeping (`docs/BLOOD_HYBRID.md`, repo cleanup):** Updated `BLOOD_HYBRID.md` through `v2.104.0` / ADR `0306` (`+166/-21` lines); removed the two 0-byte stray root files `bb` and `ls`; git-initialized `/Users/moe/blood-session-scan` (`999ed69`) and `/Users/moe/blood-brain-search` (`788878d`).

## Verification

- `bb lint` on all modified/new Wave 15 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `bb test-roster` → `359` named / `359` required (`2` live subprocess suites intentionally excluded), `0` ghosts, `0` unparsed.
- `bb certify` → run at release time for `v2.105.0`.
