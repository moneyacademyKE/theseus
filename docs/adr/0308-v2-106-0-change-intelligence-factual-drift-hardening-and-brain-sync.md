# ADR 0308 — Change Intelligence & Factual-Drift Hardening + Brain Sync (`v2.106.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.106.0`

## Context

Running `bb what-changed --since v2.95.0` and auditing `/Users/moe/Theseus/brain/knowledge/` surfaced three real drift/fidelity gaps:

1. `what_changed/strip-markdown` stripped backticks *before* running the `*italic*` regex, destroying literal `*` inside inline code globs and regexes (`test/.*\.clj` → `test/.\.clj`, `src/**/*.clj` → `src//.clj`, `0291-*.md` → `0291-.md`).
2. `render-since` dropped all highlights after the first bullet silently and lacked structured `--json` / `--max N` support; `audit-docs-drift` checked unindexed ADRs and stub bullets but did not catch broken relative links in `docs/INDEX.md` or `version.clj` vs. `CHANGELOG.md` drift.
3. Brain knowledge files lagged behind `v2.100.0`–`v2.105.0` (`repl-driven-development.md` still cited `v2.32.0` and omitted the `test/**/*.clj` `:repl-gate` exemption + Option A Blood REPL; `execution-discipline.md` omitted `--new` CLI isolation and native Blood kernels).

## Decision

1. **`src/bb_agent/what_changed.clj` + `test/bb_agent/what_changed_test.clj`:**
   - Protected inline code spans during `strip-markdown` so `*` inside globs/regexes survives verbatim.
   - Added `change-intelligence` (structured map with `:release-count`, `:total-highlights`, per-release `:highlights` & `:highlight-count`), enriched `render-since` with total highlight counts and `(+N more)` suffixes, and added `--max N` and `--json` flags to `cli-main`.
   - Extended `audit-docs-drift` with `:broken-index-links` (verifying every relative `](...)` target in `docs/INDEX.md` exists on disk) and `:version-mismatch` (`src/bb_agent/version.clj` vs. latest `CHANGELOG.md`).
2. **`src/bb_agent/doctor.clj`:** Surfaced `:broken-index-links` and `:version-mismatch` in `check-docs-drift`.
3. **Brain sync (`/Users/moe/Theseus/brain/knowledge/`):** Updated `repl-driven-development.md` (`v2.105.0`, `test/**/*.clj` `:repl-gate` exemption, Crystallizer hygiene, Option A Blood REPL) and `execution-discipline.md` (`--new` / `THESEUS_CLI_ISOLATE=1`, `bb heal --apply` ephemeral pruning, `blood-session-scan`, `blood-brain-search`).

## Verification

- `bb lint` on `what_changed.clj`, `doctor.clj`, `what_changed_test.clj` → `errors: 0, warnings: 0`, exit `0`.
- `bb-agent.what-changed-test` → `11` tests, `64` assertions, `0` failures, `0` errors.
- Live `bb doctor` `:docs-drift` → `[OK] All 296 ADRs indexed; 0 broken links; version synced; what-changed clean`.
- `bb certify` → run at release time for `v2.106.0`.
