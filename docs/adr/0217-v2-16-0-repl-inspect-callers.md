# ADR 0217 — v2.16.0: Symbolic Clojure Var Caller Finder (`repl_eval` `inspect` `kind: "callers"`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + Clojure LSP / `clojure-mcp` symbolic reference navigation (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Fixing a class of defect (Rule 22) or refactoring a helper requires enumerating every caller of `ns/var` across `src/` and `test/`. Plain text `grep` / `search` suffers from three systematic failure modes in Clojure:

1. **Alias blindness:** Callers write `taste/record!` or `ar/append-receipt!`, not the fully-qualified `bb-agent.action-receipts/append-receipt!`.
2. **Same-name collisions:** Searching unqualified `"record!"` matches `taste/record!`, `knowledge-usage/record!`, `episodic/record!`, comments, and string literals.
3. **Multi-turn triangulation:** Agents spend 2–4 tool calls grepping aliases, then grepping each alias, then manually filtering comments.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs (`grep`) | `clojure-lsp` (external daemon) | Theseus `v2.15.0` (`repl_eval`) | Theseus `v2.16.0` (`inspect kind: "callers"`) |
|---|---|---|---|---|
| **Resolves `:as` aliases** | No | Yes | No | Yes (`edamame` `ns` form analysis) |
| **Resolves `:refer` & same-ns calls** | No | Yes | No | Yes |
| **Ignores comments & string literals** | No | Yes | No | Yes (AST symbol walk) |
| **Zero daemon / zero new deps** | Yes | No (JVM/LSP startup) | Yes | Yes (pure `edamame` + `babashka.fs`) |
| **Structured line-numbered sites** | Raw text | LSP JSON | N/A | `{:callers/target :callers/count :callers/files-scanned :callers/sites [...]}` |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **AST-based `find-var-callers` in `repl_retest.clj`** | 2 | 5 | Eliminates comment/string/cross-ns false positives; resolves `:as` and `:refer` in one tool call; supports `src/` and `test/` | Does not resolve dynamic `(requiring-resolve 'ns/sym)` unless the quoted symbol matches (handled automatically because `edamame` visits quoted symbols too!) |

## 4. False-Positive & Latency Risk Check

- **File-read safety:** Skips `.git`, `target`, `node_modules`, and unreadable/unparseable files gracefully (recording skipped count, never crashing).
- **Bounded output:** Caps `:callers/sites` to `:limit` (default `50`, max `200`) so hot helpers like `config/home` never blow up context.

## 5. Recommendation

Add `find-var-callers` and `inspect-callers!` to `src/bb_agent/repl_retest.clj`, wire `"callers"` into `repl/run-repl-tool!` (`inspect` dispatch), add unit tests in `test/bb_agent/repl_retest_test.clj`, and add deterministic chaos probe `:repl-inspect-callers-resolves-aliases-refers-and-ignores-comments` (`251/251`).
