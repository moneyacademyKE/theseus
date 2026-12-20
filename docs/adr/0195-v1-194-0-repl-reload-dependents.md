# ADR 0195 — Topological Live Dependent Reload (`repl_eval` `reload` `:dependents? true`, `v1.194.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Seam:** `src/bb_agent/repl.clj`, `src/bb_agent/tools.clj`

## Context

In Clojure/Babashka REPL-Driven Development, `(require 'demo.macros :reload)` reloads `demo.macros` alone, and `:reload-all` reloads *upstream* dependencies — neither reloads *downstream* callers already loaded in the nREPL session. When a macro, protocol, or shared constant changes in `A`, downstream namespaces `B` (depends on `A`) and `C` (depends on `B`) continue executing stale macro expansions until manually reloaded in topological order or the nREPL server is restarted.

`v1.190.0` (ADR 0191) added live `ns-deps` introspection; this ADR completes the loop by adding topological dependent reloading directly to `repl_eval` `action: "reload"`.

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + `clj-reload` / `tools.namespace`)

### Feature Comparison Matrix

| Capability | OpenCrabs | `tools.namespace` / `clj-reload` | Theseus Before (`v1.193.0`) | Theseus After (`v1.194.0`) |
| --- | --- | --- | --- | --- |
| Reload single ns (`:reload`) | None | Yes | Yes (`action: "reload"`) | Yes |
| Reload upstream deps (`:reload-all`) | None | N/A | Yes (`:all? true`) | Yes |
| Topological downstream dependent reload | None | Full disk scan + `remove-ns` | None (manual sequential reloads or server restart) | `:dependents? true` (BFS topological order over loaded `(all-ns)`) |
| Preserves `defonce` state | N/A | `tools.namespace` wipes via `remove-ns`; `clj-reload` preserves | Preserved | Preserved (uses `(require dep :reload)`, never `remove-ns`) |
| Zero extra dependencies | N/A | External library dependency | Zero extra deps | Zero extra deps (pure Babashka `(all-ns)` + `ns-aliases` + `ns-refers`) |

### Benefits & Tradeoffs

- **Benefits:**
  - Re-expands macros and refreshes downstream callers across multi-hop chains (`A -> B -> C`) in a single fast nREPL round-trip without restarting the server or wiping `defonce` atoms.
  - Accepts either `:ns` or `:file` (consistent with `reload` and `inspect ns-deps`).
  - Stops cleanly on the first failing dependent and returns `:failed-dependent {:ns ... :error ...}` alongside `:reloaded-dependents`.
- **Tradeoffs:**
  - Only reloads **already-loaded** dependents in `(all-ns)` (bounded to 32, skipping `clojure.*`, `babashka.*`, `sci.*`, `user`), which is exact for live nREPL state and avoids loading unrelated disk files.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| Add `clj-reload` / `tools.namespace` dep | High (violates Rule 19 zero-new-deps) | Medium | Reject |
| Restart nREPL server on every macro edit | Low | Low (destroys live session vars, atoms, taps, and warm caches) | Reject |
| **Pure live topological BFS dependent reload (`:dependents? true` in `repl.clj`)** | **Low (~45 LOC pure Babashka)** | **High (1-call live macro/protocol propagation across loaded dependents)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Opt-in via `:dependents? true` (default behavior of `action: "reload"` is 100% unchanged). Excludes runtime/system namespaces (`clojure.*`, `babashka.*`, `sci.*`, `user`).
- **Latency:** Single nREPL round-trip (`< 15ms` for typical 1–5 dependent chains).

## Decision

Add `:dependents? true` support to `repl_eval` `action: "reload"` via `reload-with-dependents!` in `src/bb_agent/repl.clj`, advertise `dependents?` in `src/bb_agent/tools.clj`, and pin a live macro-re-expansion test (`demo.macros -> demo.mid -> demo.app`) in `test/bb_agent/v1109_full_rdd_test.clj` + deterministic chaos probe in `src/bb_agent/chaos_probes_ops.clj`.

## Empirical Receipts

- **Baseline (`v1.193.0`):** After editing a macro in `demo.macros` from `(+ x 1)` to `(+ x 10)` and running `reload` on `demo.macros`, `(demo.app/compute 5)` still returned `6` (stale expansion in `demo.mid`/`demo.app`).
- **After (`v1.194.0`):** `reload` with `:dependents? true` reloads `demo.macros`, then `["demo.mid" "demo.app"]` in topological order (`:reloaded-dependents ["demo.mid" "demo.app"]`), and `(demo.app/compute 5)` immediately returns `15`.
