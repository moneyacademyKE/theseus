# ADR 0254: Rolling Lossless Session Compaction, Turn-0 CodeGraph Prefetch, & Unified Self-Heal Hygiene (`v2.52.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.52.0`

## Context

Even with per-field capping (`v2.51.0`), 8 active sessions held **65.28 MB** of accumulated historical `:tool/results` across 25–76 turns (`150+` medium-sized tool results per turn). Meanwhile, Turn-0 `prefetch-block` previewed files named in the prompt without surfacing their CodeGraph-ranked affected tests, and `self-heal/heal!` did not yet automatically invoke `archive-stale-plans!`, `prune-terminal-social-jobs!`, or `compact-bloated-sessions!`.

## Decision

1. **Rolling lossless session compaction (`src/bb_agent/session.clj`):**
   - `compact-session-file!` retains the newest `keep-full` (default `5`) turns verbatim, archives older raw turns losslessly to `state/sessions/archive/<id>.edn`, and slims older turns in the hot session file via `slim-old-turn` (preserving `:user/input`, `:assistant/final`, telemetry, and compact `[{:tool/name :status}]` summaries).
   - Live pass reduced 8 bloated hot sessions from **65.28 MB → 11.09 MB (-83%)**, flipping `bb doctor` `:session-bloat` to `[OK]` (`15/15 [OK]`).
2. **Turn-0 CodeGraph Prefetch (`src/bb_agent/prefetch.clj`):**
   - When `prompt` names one or more `.clj` files, `prefetch-block` automatically attaches up to 5 CodeGraph-ranked affected test files on Round 0 with zero tool calls.
3. **Unified `self-heal/heal!` hygiene (`src/bb_agent/self_heal.clj`):**
   - Wired `archive-stale-plans!`, `prune-terminal-social-jobs!`, and `compact-bloated-sessions!` directly into `self-heal/heal!` so boot and periodic self-heal keep `state/` permanently lean.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb doctor`: `15/15 [OK]` including `:session-bloat` (`exit=0`)
- `progress-guard-test` + `self-heal-test`: `23 tests, 134 assertions, 0 failures, 0 errors` (`exit=0`)
- `bb certify`: `100/100 (Grade A+)`, all 6 gates PASS (`exit=0`)
