# ADR 0233 — Execution Call-Flow Graphs (`graph`) & Domain I/O Lenses (`lens`) from Remaining FlowStorm Plugins (`v2.32.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + `flow-storm-async-flow-plugin`, `flow-storm-cljs-compiler-plugin`, `flow-storm-web-plugin`

## 1. Rich Hickey Gap Analysis — All Remaining Official FlowStorm Plugins

| Official FlowStorm Plugin | What It Does on JVM | Why Direct Port Is Wrong for Theseus | Underlying Simple Data Abstraction (The Steal) |
|---|---|---|---|
| `flow-storm-async-flow-plugin` | Visualizes `clojure.core.async.flow` process graphs & message activity | Theseus runs Babashka + JDK 25 Virtual Threads, not `core.async.flow` | **Weighted directed execution graph** derived from `:parent-idx` → `:idx` (`nodes` + `edges` + `mermaid` `flowchart LR`) |
| `flow-storm-cljs-compiler-plugin` | Graphs ClojureScript compiler pass recordings as an interactive DAG | Theseus is Babashka Clojure, not a CLJS compiler | Same **weighted directed execution graph** with latency/error hotspots and Flowbook embedding |
| `flow-storm-web-plugin` | Captures `httpkit` / `ring` / `next-jdbc` requests & links downstream SQL queries | Theseus uses `babashka.http-client`, `go-sqlite3`, Datalog, and agent tools — not `httpkit`/`ring`/`next-jdbc` | **Pluggable Domain I/O Lens (`:op "lens"`)** over recorded frames extracting `:http`, `:sql`, and `:tool` events with secret-redacted URLs/queries and parent-request attribution |

### Complexity vs. Utility Matrix

| Steal | Utility (1–10) | Complexity (1–10) | Risk (1–10) | Verdict |
|---|---:|---:|---:|---|
| **`:op "graph"` (nodes, edges, Mermaid `flowchart LR`, embedded in Flowbooks)** | **9 / 10** | **2 / 10** | **0 / 10** | **BUILD NOW** — pure data transform over `:parent-idx` / `:idx`; zero runtime overhead |
| **`:op "lens"` (`:http` / `:sql` / `:tool` / `:auto` domain I/O extractor)** | **8.5 / 10** | **2 / 10** | **1 / 10** | **BUILD NOW** — pure classifier over traced frames; secret-redacts URLs/queries; zero framework coupling |
| Framework-specific `httpkit`/`core.async.flow`/`cljs` adapters | **1 / 10** | **8 / 10** | **5 / 10** | **SKIP** — wrong libraries for Babashka |

## 2. Decision

Add two pure, zero-dependency timeline views in `src/bb_agent/repl_flowbook.clj` and expose them via `repl_eval {:action "trace" :op "graph"|"lens"}`:
1. **`build-call-graph` (`:op "graph"`):** Derives `{:nodes [...] :edges [...] :mermaid "flowchart LR\n..."}` from any recorded timeline (weighted by call count, error count, and total ms; marks erroring nodes in Mermaid). Also embeds the `mermaid` block automatically into Markdown Flowbooks (`render-markdown`).
2. **`extract-io-lens` (`:op "lens"`):** Classifies traced frames into `:http` (HTTP/provider/Telegram requests with redacted URL/method/status), `:sql` (SQLite/Datalog queries), and `:tool` (agent tool invocations), attaching `:root-idx` / `:parent-fn` causal attribution so you immediately see which request triggered which downstream I/O calls.

## 3. Verification Plan
- **Unit suite:** Expand `test/bb_agent/repl_flowbook_test.clj` covering `build-call-graph` (weighted edges, error node styling, Mermaid output, Markdown Flowbook embedding) and `extract-io-lens` (`:http`, `:sql`, `:tool`, secret-redacted URLs, live `repl_eval {:action "trace" :op "graph"|"lens"}`).
- **Chaos probe:** `:repl-trace-graph-and-domain-io-lens-derive-mermaid-and-redacted-io-events` in `src/bb_agent/chaos_probes_v196.clj` (`267/267`).
