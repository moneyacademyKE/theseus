# ADR 0290 — Polyglot Smart Shell Timeouts, Append Seam Echo, & Deduplicated Taste Logs (`v2.88.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.88.0`

## Context

Empirical analysis of 16 parallel BloodBankai/BloodUnison `theseus v2.87.0` sessions (`906` tool calls) revealed three recurring friction classes:
1. `shell_diag/long-running-cmd-re` omitted `blood`, `gleam`, `go`, `pytest`, and `cargo check` (and path-prefixed `/path/to/blood --db ... check`), causing build/test invocations to hit short default timeouts and triggering 55–107-call background-polling loops.
2. `write_file {:append? true}` returned only `:bytes` without echoing the new line count or tail lines, causing models to lose track of the append seam and duplicate top-level definitions across incremental writes.
3. `autonomy_wiring` logged repeated duplicate taste violation terms (`["edit" "edit" ... 29x]`) even on headless `:cli` turns.

## Decision

1. Extend `long-running-cmd-re` in `src/bb_agent/tool/shell_diag.clj` to grant 180s to `blood check|test|build|lint` (with optional path prefix and flags), `gleam`, `go`, `pytest`, and `cargo check`.
2. Return `{:total-lines N :tail-lines [...]}` (last 3 lines) from `write_file {:append? true}` in `src/bb_agent/tool/file_io.clj`, and raise inline `write_file :verify_cmd` timeout from `30s` → `60s`.
3. Deduplicate taste violation terms and suppress stderr taste-compliance noise on `:cli` surface in `src/bb_agent/autonomy_wiring.clj`.
