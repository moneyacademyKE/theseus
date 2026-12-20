# ADR 0199 — Structured Live `find-doc` Introspection in `repl_eval` (`v1.198.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + 2025/2026 Clojure nREPL AI-agent introspection workflows (`clojure-mcp`, live symbol/doc discovery)

---

## Context

`repl_eval` (`action: "inspect"`) currently supports `apropos` (which matches **symbol names only** via `clojure.repl/apropos`) and `doc` (which requires already knowing the exact qualified symbol). When an agent searches for a capability by concept or behavior (e.g. `"backoff"`, `"retry_after"`, `"redacts"`), `apropos` misses every function whose name doesn't literally contain the query, while raw `clojure.repl/find-doc` dumps unbounded walls of stdout text and buries project functions beneath `clojure.core`.

---

## Rich Hickey Gap Analysis

### 1. Feature Comparison

| Capability | Theseus `v1.197.0` | Target `v1.198.0` | Gap Impact |
|---|---|---|---|
| **Symbol-name search (`apropos`)** | Returns up to 50 symbol names | Retained unchanged | Misses docstring-only concept matches |
| **Docstring + symbol search (`find-doc`)** | **Missing** | Structured, bounded search across symbol names & `:doc` metadata (`take 25`) | Finds capabilities by intent without grepping the whole repo |
| **Ranking order** | Unordered / `clojure.core`-heavy | Project & library namespaces sorted **before** `clojure.*` | Surfaces repo helpers first |
| **Payload discipline** | N/A | Single-line clipped `:doc` (`<= 140` chars) + `:arglists` + `:symbol` | Zero stdout bloat or context pollution |

### 2. Benefits & Trade-offs

| Aspect | Benefit | Trade-off / Risk | Mitigation |
|---|---|---|---|
| **Structured `find-doc` in `repl_ops/inspect!`** | Zero new deps; works over existing persistent nREPL session | Only searches namespaces already loaded in the nREPL JVM | Agents already load target namespaces via `eval`/`reload`/`test`; documented clearly in tool schema |
| **140-char doc snippet + 25-item cap** | Predictable token footprint | Full docstring requires follow-up `inspect doc` | Intended two-step discovery: `find-doc` → `doc`/`source` |

### 3. Complexity vs Utility Matrix

| Option | Complexity (1–5) | Utility (1–5) | Net Priority | Decision |
|---|---:|---:|---:|---|
| Structured `find-doc` in `repl_ops/inspect!` | 1 | 5 | **+4 (Critical)** | **Ship in `v1.198.0`** |
| Disk-wide full-text docstring indexer | 4 | 2 | **-2 (Bloat)** | **Reject** (duplicates `search` tool) |

---

## Decision

1. Add `:find-doc` (`kind: "find-doc"`) to `repl_ops/inspect!` in `src/bb_agent/repl_ops.clj` (keeping file `<= 500` LOC) and advertise it in `src/bb_agent/tools.clj`.
2. Verify live in Babashka nREPL, promote into `test/bb_agent/v1118_rdd_introspection_reload_test.clj`, and add deterministic chaos probe `:rdd-inspect-find-doc-ranks-project-vars-before-core` in `src/bb_agent/chaos_probes_hardening.clj`.
