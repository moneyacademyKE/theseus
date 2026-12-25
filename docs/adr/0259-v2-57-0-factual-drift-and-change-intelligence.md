# ADR 0259: Factual Drift Gate (`:docs-drift`) & Multi-Release Change Intelligence (`v2.57.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.57.0`)

## Context

Live inspection of `v2.55.0`–`v2.56.0` exposed two coupled defect classes:
1. **Change Intelligence parser bugs (`what_changed.clj`):** `Wave N —` / `Phase N —` release bullets collapsed to bare `"• Wave 1"` stubs; Clojure bang symbols (`self-heal/heal!`, `compact-session-file!`) prematurely terminated sentences; `**Bold (`...`):**` leaked trailing `*`; and `bb what-changed` had no `--since vX.Y.Z` multi-release rollup.
2. **Non-brain factual drift with no mechanical gate:** `docs/INDEX.md` was missing 19 ADRs (`0239`–`0247`, `0249`–`0258`), `config.example.edn` still documented the retired `:goal` runner (ADR 0138) while omitting `:tools/mode`, `:reasoning-effort`, `:max-stagnant-ms`, and `:pacing-nudge-ms`, and `README.md` lagged behind active CLI commands.

## Decision

1. **Fix `src/bb_agent/what_changed.clj`:** Strip `Wave`/`Phase`/`Engine` prefixes, add Clojure-bang-safe `first-sentence` scanning, clean trailing markdown `*`, and add `render-since` / `since` / `cli-main` (`bb what-changed --since vX.Y.Z`).
2. **Close the defect class mechanically (Rule 22):** Add pure `what-changed/audit-docs-drift` checking that every `docs/adr/NNNN-*.md` is indexed in `docs/INDEX.md` and that the latest release renders zero stubbed `what-changed` points; wire it into `bb doctor` as `:docs-drift` (`20/20` checks, fail-soft outside repo root).
3. **Sync live repo docs:** Index all missing ADRs in `docs/INDEX.md`, replace the retired `:goal` block in `config.example.edn` with active Code Mode / Progress Guard keys, and update `README.md` commands.

## Consequences

- `bb what-changed` renders crisp, complete plain-English notes on Wave-structured releases and supports multi-release `--since vX.Y.Z` rollups.
- `bb doctor` (`:docs-drift`) catches any unindexed ADR or stubbed release note automatically on every run.
