# ADR 0319 — Live Hot-Path Wiring for Tier-1 Native Blood Kernels (`v2.117.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.117.0`)
- **Context:** ADR 0318 (`v2.116.0`) shipped four standalone native Blood kernels (`blood-coords`, `blood-file-search`, `blood-usage-stats`, `blood-shell-lexer`) with `bb blood:*` tasks and Babashka adapters. To deliver their speedups on live agent turns and operator commands without regressing warm-cache or in-process hot paths, each seam was benchmarked before wiring.

## Decision

1. **`file_search` (`src/bb_agent/tool/file_search.clj`):** Delegate cold-cache literal directory searches on large trees (`>= 40` files, `offset = 0`, `context_lines = 0`, non-regex, non-secret subtree) to native `blood-file-search` (`15.88 ms` vs `33.24 ms`). Small directories (`< 40` files) and warm caches stay on the `< 1 ms` in-process `search-text-cache`. Zero-match results fall through so `zero-match-hint` still fires.
2. **`coordinates` (`src/bb_agent/coordinates.clj`):** Add `--fast` / `--blood` flag to `bb coords` delegating to native `blood-coords` (`30.72 ms` vs ~`35s`, `~1,100×` faster), keeping bare `bb coords` 100% backwards-compatible with its `:undecidable`/`:external`/`:immaterial` semantics.
3. **`stats` (`src/bb_agent/stats.clj`, `bb.edn`):** Add `stats/fast-usage-summary`, `stats/print-fast-summary!`, and `bb stats:fast` backed by native `blood-usage-stats` (`14.97 ms` vs `165.43 ms`, `11.1×` faster), preserving `usage/report`'s TYSA pricing-honesty & fallback accounting.
4. **Code Mode (`src/bb_agent/blood_codemode.clj`):** Expose `audit-coords!`, `search-files!`, `usage-stats!`, and `lex-shell!` in `bindings-map` and `helpers-doc`.
5. **Empirical Guard on `shell_lexer`:** Measured `bb-agent.shell-lexer/lex` in-process at **`0.134 ms`** vs 1-shot subprocess `blood-shell-lexer` at **`5.73 ms`** (`43×` slower due to POSIX fork+exec). Single-command `shell_lexer` remains in-process Babashka; `blood-shell-lexer` is exposed for CLI/Code Mode/batch workflows.

## Verification

- Targeted suites (`blood-fastpath-wiring-test`, `blood-codemode-test`, `v1105-hot-path-speed-test`, `v1110-rdd-bottlenecks-test`, `coordinates-test`): PASS.
- `bb lint` (`0` errors, `0` warnings), `bb test:fast` PASS, `bb doctor` (`[OK]`), `bb certify` **`100/100 (Grade A+)`**.
