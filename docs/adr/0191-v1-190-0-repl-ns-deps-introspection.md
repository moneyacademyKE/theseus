# ADR 0191 — Live REPL Namespace Dependency & Dependent Introspection (`v1.190.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Seam:** `src/bb_agent/repl.clj`, `src/bb_agent/tools.clj`

## Context

In live REPL-Driven Development (RDD), editing or reloading a Clojure/Babashka namespace requires two runtime facts that static file reads cannot reliably supply:
1. **Exact lexical alias/refer map (`ns-aliases`, `ns-refers`):** When evaluating probes in a target namespace (`repl_eval` with `:ns`), guessing aliases (`str` vs `s`, `fs` vs `io`, `tr` vs `rich`) causes avoidable `No such namespace` / `Unable to resolve symbol` eval errors.
2. **Live loaded reverse dependents (`all-ns` graph):** When modifying a shared helper, macro, or protocol in `bb-agent.X`, reloading `bb-agent.X` alone leaves already-loaded callers referencing stale definitions. Knowing which loaded namespaces currently alias or refer `bb-agent.X` tells the agent immediately what downstream namespaces exist in the active nREPL session.

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + Clojure-MCP / CIDER)

### Feature Comparison Matrix

| Capability | OpenCrabs | CIDER / `clojure-mcp` | Theseus Before (`v1.189.0`) | Theseus After (`v1.190.0`) |
| --- | --- | --- | --- | --- |
| Live namespace aliases (`ns-aliases`) | None (Rust/no Clojure nREPL) | `refactor-nrepl` `namespace-aliases` middleware | None (must `read_file` top of file or hand-write eval) | `repl_eval` `action: "inspect" kind: "ns-deps"` (`:ns/aliases`) |
| Non-core referred vars (`ns-refers`) | None | CIDER `ns-vars-with-meta` | Only `ns-interns` via `kind: "ns-vars"` | Grouped by source ns (`:ns/refers`, excluding `clojure.core`) |
| Live loaded reverse dependents | None | `tools.namespace` / `clj-reload` graph | None (requires `search` grep across repo) | Live `(all-ns)` reverse scan (`:ns/dependents`, `:ns/dependent-count`) |
| Accepts `:target` ns OR `:file` path | N/A | Namespace symbol only | `kind: "tests"` only | Both `:target` and `:file` supported |
| Zero extra dependencies | N/A | Requires `tools.namespace` / middleware | Zero extra deps | Zero extra deps (pure Babashka `ns-aliases`, `ns-refers`, `all-ns`) |

### Benefits & Tradeoffs

- **Benefits:**
  - Eliminates blind alias guessing and static `search` calls before evaluating/reloading in a namespace (1 fast nREPL round-trip vs. `read_file` + `search`).
  - Exposes exact runtime reverse dependents loaded in the active session so the agent knows which downstream namespaces to reload or test after a shared edit.
  - Zero new dependencies (`bb.edn` untouched), keeps `repl_ops.clj` at 500 LOC by placing `inspect-ns-deps!` alongside `inspect-tests!` in `repl.clj`.
- **Tradeoffs:**
  - Reverse dependents reflect **loaded** namespaces in the active nREPL session (not unloaded files on disk) — explicitly documented via `:ns/dependents-scope :loaded-nrepl` so agents never mistake it for a whole-repo static grep.
  - Bounded to 64 dependents (`:ns/truncated?`) and 64 referred namespaces to keep responses compact.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| Add `tools.namespace` / `clj-reload` dependency | High (violates Rule 19 zero-new-deps + Babashka compatibility risk) | Medium | Reject |
| Static `edamame` repo-wide `ns` form parser | Medium (disk walk + cache invalidation) | Medium (misses runtime `require`/`alias` state) | Reject |
| **Pure live nREPL `inspect` (`kind: "ns-deps"`) via `ns-aliases` + `ns-refers` + `(all-ns)`** | **Low (~45 LOC in `repl.clj` + 1-line schema update in `tools.clj`)** | **High (instant runtime aliases, refers, and loaded dependents)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Read-only introspection; only auto-requires the single requested namespace if not yet loaded (matching `kind: "tests"` and `kind: "dir"`). Never mutates files or reloads other namespaces.
- **Latency:** Single persistent nREPL evaluation (`< 5ms` warm, ~220ms cold server start).

## Decision

Add `kind: "ns-deps"` (also accepting `ns_deps`) to `repl_eval` `action: "inspect"` in `src/bb_agent/repl.clj`, supporting either `:target` (namespace string) or `:file` (Clojure file path), returning structured `:ns/aliases`, `:ns/refers`, `:ns/dependents`, `:ns/dependent-count`, `:ns/truncated?`, and `:ns/dependents-scope :loaded-nrepl`. Advertise `ns-deps` in `src/bb_agent/tools.clj` and pin it with a unit test + deterministic chaos probe.

## Empirical Receipts

- **Baseline (`v1.189.0`):** `repl_eval` `{:action "inspect" :kind "ns-deps" :target "bb-agent.telegram-delight"}` returned `:status :error` (`"Invalid inspect request (kind=ns-deps, target=\"bb-agent.telegram-delight\")"`).
- **After (`v1.190.0`):** Returns `:status :ok` with exact sorted `:ns/aliases` (12 aliases for `bb-agent.telegram-delight`), `:ns/refers`, and live `:ns/dependents` (`["bb-agent.telegram-flow"]` when `bb-agent.telegram-flow` is loaded in the same nREPL session), plus `:file` path resolution parity.
