# ADR 0213 — v2.12.0: Built-In Live RDD Micro-Benchmark (`repl_eval` `inspect` `kind: "bench"`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + `criterium` / `hyperfine` percentile benchmarking adapted for Babashka SCI nREPL (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`criterium.core/bench` does not run on Babashka/SCI, and `time` returns only a single un-warmed wall-clock print to stdout with no percentiles (`p50`/`p95`) or structured EDN output. Consequently, agents repeatedly hand-wrote ad-hoc `System/nanoTime` `dotimes` loops whenever measuring hot-path latency or verifying before/after performance deltas.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs (`bb -e (time ...)`) | `hyperfine` (external CLI) | Theseus `v2.11.0` (`repl_eval`) | Theseus `v2.12.0` (`inspect kind: "bench"`) |
|---|---|---|---|---|
| **Warmup + percentile stats** | Single un-warmed print | Subprocess cold-start only | Hand-written `System/nanoTime` boilerplate | 5 warmup runs + `min` / `p50` / `p95` / `mean` / `max` in ms |
| **In-process warm nREPL timing** | No (includes JVM/bb startup) | No | Manual | Yes — isolates pure function latency in live nREPL |
| **Auto-require qualified head** | Manual `(require ...)` | Manual | Only on `doc`/`source`/`macroexpand` | Automatic via `edamame` form inspection |
| **Time-budget safety** | None | `--runs` | Can time out on slow exprs | Hard `2000 ms` wall-clock ceiling stops early cleanly |
| **Zero deps** | Yes | External binary | Yes | Yes (0 new `bb.edn` deps) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Bounded `inspect-bench!` in `repl_retest.clj`** | 1 | 5 | One-call structured `{:bench/iterations :bench/min-ms :bench/p50-ms :bench/p95-ms :bench/mean-ms :bench/max-ms :bench/sample-value}` inside live nREPL | SCI has no HotSpot JIT; 5 warmups stabilize nREPL/cache overhead without pretending to be JVM Criterium |

## 4. False-Positive & Latency Risk Check

- **Timeout safety:** Bounded to `1..200` iterations (default `25`) and stops collecting samples once wall time exceeds `2000 ms`, so even a 500 ms expression completes cleanly in ~2s.
- **Syntax safety:** Pre-validates `:target` with `edamame/parse-string` before sending to nREPL.

## 5. Recommendation

Add `build-bench-code` and `inspect-bench!` to `src/bb_agent/repl_retest.clj`, wire `"bench"` into `repl/run-repl-tool!` (`inspect` dispatch), add unit tests in `test/bb_agent/repl_retest_test.clj`, and add deterministic chaos probe `:repl-inspect-bench-returns-warmed-percentiles-and-sample-value` (`247/247`).
