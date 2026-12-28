# ADR 0318 — Four Tier-1 Native Blood Kernels: `blood-coords`, `blood-file-search`, `blood-usage-stats` & `blood-shell-lexer` (`v2.116.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.116.0`)
- **Context:** Following the `61,801` LOC codebase audit of `src/bb_agent/` (`~25%` Tier-1 CPU/scan/lex workloads replaceable in native Blood for `2×–1,100×` speedups without touching SCI/REPL/warm-eval paths), four highest-ROI Tier-1 kernels were identified: brain coordinate auditing (`coordinates.clj`, ~`35s`), telemetry aggregation (`usage.edn`), workspace literal search (`file_search.clj`), and shell lexical safety tokenization (`shell_lexer.clj`).

## Decision

Ship four standalone native Blood v0.0.23 kernels installed to `~/.local/bin/` alongside Babashka Strangler Hybrid adapters (`src/bb_agent/blood_*.clj`), `bb.edn` operator tasks (`bb blood:{coords,search,stats,lex}`), and rostered unit test suites with graceful pure-Babashka fallbacks and zero new `bb.edn` dependencies:

| Kernel | Repo & Commit | Binary | Native Wall-Clock | Babashka Baseline | Speedup | Parity |
|---|---|---|---:|---:|---:|---|
| `blood-coords` | `/Users/moe/blood-coords` (`1b5e282`) | `~/.local/bin/blood-coords` (`295K`) | **`30.72 ms`** (`308` files / `406` refs) | ~`35,000 ms` | **`~1,100×`** | Exact (`=`) |
| `blood-usage-stats` | `/Users/moe/blood-usage-stats` (`6662f4e`) | `~/.local/bin/blood-usage-stats` (`311K`) | **`14.06 ms`** bare / `14.97 ms` adapter (`2.07 MB` / `7,341` recs) | `165.43 ms` | **`11.1×`** | Exact (`=`) |
| `blood-file-search` | `/Users/moe/blood-file-search` (`8c0eb2f`) | `~/.local/bin/blood-file-search` (`279K`) | **`15.88 ms`** (`257` files / `235` matches) | `33.24 ms` | **`2.1×`** | Exact (`=`) |
| `blood-shell-lexer` | `/Users/moe/blood-shell-lexer` (`e4ea1e3`) | `~/.local/bin/blood-shell-lexer` (`230K`) | **`3.40 ms`** (9-segment chained pipeline) | — | Sub-4 ms CLI | Fallback to `shell-lexer` |

## Consequences

- **Positive:** Theseus now ships **9 native Blood binaries** (`bloodbankai`, `bloodunison`, `blood-session-scan`, `blood-brain-search`, `blood-codegraph`, `bloodbender`, `blood-coords`, `blood-file-search`, `blood-usage-stats`, `blood-shell-lexer`), all with graceful pure-Babashka fallback when binaries are absent.
- **Zero-regression boundary:** SCI/REPL (`warm_eval`, `repl_eval`, `run_workflow`) remains in Babashka where it has a `1,000×+` advantage over cold-start native binaries.
- **Verification:** `21/21` Blood VM unit tests (`blood test --engine vm`), `25` Babashka unit tests (`156` assertions), `bb lint`, `bb test:fast`, `bb doctor`, and `bb certify` (`100/100 Grade A+`).
