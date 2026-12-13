# ADR 0123: `v1.110.0` — Eliminating All 7 Codebase Bottlenecks to Fluid REPL-Driven Development

- **Status:** Accepted
- **Date:** 2026-12-13
- **Release:** `v1.110.0`
- **Benchmark Bar:** OpenCrabs + ClojureMCP / Calva Backseat Driver (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

## Context

After shipping full RDD primitives in `v1.109.0` (ADR `0122`), a systematic audit of every file touching `repl_eval`, `clj_edit`, `write_file`, `edit_file`, `tools.clj`, and `tool.clj` uncovered **7 concrete friction and latency bottlenecks** that degraded real-world RDD workflows:

| # | Bottleneck | Location | Real Impact | Fix in `v1.110.0` |
|---|---|---|---|---|
| 1 | **Lazy-tools deadlock** | `tools.clj:416` (`core-lazy-tools`) | With `:tools/lazy? true` + `:repl/enforce true`, `repl_eval` and `clj_edit` were hidden behind `discover_tools`, causing a turn-1 `:repl-gate` deadlock | Include `"repl_eval"` and `"clj_edit"` in `core-lazy-tools` |
| 2 | **`clj_edit` stale-read & full search-cache wipe** | `clj_edit.clj:198`, `tool/file.clj:301` | `clj_edit` cleared the entire 1,073-file search cache AND didn't update `mark-fully-read!`, causing false `"modified externally"` rejections on subsequent `edit_file`/`write_file` | Expose `evict-search-text-cache!` (single-file eviction) and update `mark-fully-read!` when session had read the file |
| 3 | **`write_file` skipped post-edit live reload** | `tool/file.clj:391` | Whole-file Clojure writes (`AGENTS.md` Rule 13) left the live REPL stale while `edit_file` and `clj_edit` reloaded | Wire `repl-ops/try-reload-file-ns!` into `write_file!` for Clojure files |
| 4 | **`run-test!` required manual test-ns & didn't reload source-ns** | `repl_ops.clj:100` | Running tests for `src/foo/bar.clj` required guessing `foo.bar-test` and risked testing stale `foo.bar` if `foo.bar` was edited externally | Accept `:file` in `run-test!` (auto-deriving `*-test` ns) and auto-reload matching source ns before test ns |
| 5 | **Double TCP handshake on every warm eval** | `repl_session.clj:159` | `ensure-port!` opened+closed a throwaway `port-reachable?` TCP socket before `bencode-exchange!` opened a second socket | Trust O(1) `Process/.isAlive` for managed servers; only restart on actual `:connect-error?` |
| 6 | **Unconditional 20ms sleep in `read-taps!`** | `repl_ops.clj:55` | `read-taps!` took `26.43 ms/op` even when taps were already buffered | Only sleep 10ms when `@@buf` is empty, dropping buffered reads to `~1 ms/op` |
| 7 | **Non-substantive `:repl-gate` unlock** | `tool.clj:196` | Calling `repl_eval {:action "status"}` or `"clear-taps"` incremented `:repl/evals` and unlocked editing `.clj` files | Only increment `:repl/evals` on substantive RDD actions (`eval`, `test`, `reload`, `inspect`, `taps`) |

## Complexity vs Utility Matrix

| Fix | Complexity (1–5) | Utility / Friction Removed (1–5) | Latency Impact | Verdict |
|---|---|---|---|---|
| `core-lazy-tools` RDD parity | 1 | 5 | Eliminates wasted `discover_tools` LLM turn | **Ship** |
| `clj_edit` single-file cache evict + `mark-fully-read!` | 1 | 5 | Preserves 1,072 cached search files + kills false stale-read blocks | **Ship** |
| `write_file` post-edit live reload | 1 | 5 | Zero when no REPL active; `~1 ms` when active | **Ship** |
| `run-test!` `:file` auto-discovery + source-ns reload | 2 | 5 | Eliminates stale-source test runs & ns guessing | **Ship** |
| Skip throwaway `port-reachable?` on live managed server | 1 | 4 | Cuts warm eval TCP handshakes in half (`0.81 → ~0.45 ms/op`) | **Ship** |
| Conditional sleep in `read-taps!` | 1 | 4 | `26.43 ms/op` → `~1 ms/op` when taps present | **Ship** |
| Substantive-action `:repl/evals` accounting | 1 | 4 | Prevents rubber-stamp `status` unlock | **Ship** |

## Decision

Implement all 7 bottleneck fixes in `v1.110.0` via Red/Green TDD (`test/bb_agent/v1110_rdd_bottlenecks_test.clj`), expand `bb chaos` to **182 probes**, verify empirical before/after benchmarks, certify `100/100 A+`, and deploy live.
