# ADR 0309 — Wave 16: Option 2 Strangler Hybrid Complete — Kernel #3 `blood-codegraph`, 5-Kernel Watch, Telegram Gate Fix & Expanded E2E (`v2.107.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.107.0`

## Context

To complete **Option 2 (Strangler Hybrid: Babashka brain + selective native Blood kernels)** across all measured CPU-bound pure data paths, one final hotspot remained: repo-wide static Clojure CodeGraph scanning (`611` files, `111k+` LOC). In addition, `blood_health_watch` needed opt-in forwarding for all 5 hybrid binaries, `blood_hybrid_e2e_test` needed live coverage of the new kernels, and `telegram_intake.clj`'s `/blood` operator gate needed auditing across the new subcommands.

## Decision

1. **Option 2 Kernel #3 — Native Blood `blood-codegraph` (`/Users/moe/blood-codegraph` → `/Users/moe/.local/bin/blood-codegraph`, `263 KB` `arm64`, git-initialized):** Zero-GC static Clojure walker extracting files, LOC, defs, tests, `:require` edges, and `--callers SYM` hits (`blood test 1/1`, `blood check` OK). Wired into Theseus via `src/bb_agent/blood_codegraph.clj` (graceful pure-Babashka fallback with exact parity), `test/bb_agent/blood_codegraph_test.clj`, and `bb blood:graph` in `bb.edn` (plus `--include-brain` flags on `bb blood:doctor`, `bb blood:bench`, and `bb blood:watch`).
2. **5-Kernel Latency Watch (`src/bb_agent/blood_health_watch.clj`, `test/bb_agent/blood_health_watch_kernels_test.clj`):** Forwarded `:include-scan?`, `:include-brain?`, `:scan-bin`, and `:brain-bin` through `check!` while keeping default 3-binary `check!` byte-identical (`48` tests / `206` assertions with `blood-health-watch-test`).
3. **Telegram `/blood` Operator Gate Fix (`src/bb_agent/telegram_intake.clj`, `test/bb_agent/blood_telegram_read_only_test.clj`):** Closed a real privilege gap where `/blood sync --apply` and `/blood watch --save` were reachable by non-operators in group chats; replaced `blood-code-subcommands` with `blood-mutating-subcommands` (`#{:bankai :unison :repl :sync}`) + `blood-operator-only?` (also gating `:watch` + `:save?`), while keeping read-only `doctor`/`help`/`scan`/`brain`/bare `watch` open (`20` tests / `185` assertions with `blood-telegram-wiring-test`).
4. **Expanded Live E2E Suite (`test/bb_agent/blood_hybrid_e2e_test.clj`):** Added 10 new tests (`27` tests / `368` assertions total, `0` temp leftovers) covering `blood_session_scan`, `blood_brain_search`, `/blood scan`, `/blood brain`, `scan-sessions!`, `search-brain!`, optional tool wiring, and 5-probe `doctor!`.
5. **100% Fast-Unit Roster & Docs (`test/bb_agent/unit_runner.clj`, `docs/BLOOD_HYBRID.md` `c6f6817`):** Registered all 3 new Wave 16 unit suites (`362` named / `362` required out of `364` — only the 2 live subprocess suites excluded) and updated `BLOOD_HYBRID.md` through `v2.106.0` / ADR `0308`.

## Verification

- **Live `blood-codegraph` benchmark (`611` `.clj` files, `111,114` LOC):** **`40.62 ms`** for full graph + defs + tests + `4,118` edges (**`4.10×` faster** than Babashka defs-only walk).
- **Live 5-probe `bb blood:doctor --include-scan --include-brain`:** `total 5 ok 5 fail 0 missing 0 slowest 6.79 ms`.
- `bb lint` on all modified/new Wave 16 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `bb test-roster` → `362` named / `362` required, `0` ghosts, `0` unparsed.
- `bb certify` → run at release time for `v2.107.0`.
