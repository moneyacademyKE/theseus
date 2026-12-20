# ADR 0232 — Interactive Flowbooks: Datafy Serialization, Annotated Chapters, Self-Contained HTML Notebooks & Markdown Post-Mortems (`v2.31.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + `flow-storm/flow-storm-flowbook-plugin`

## 1. Context

In `v2.30.0` (ADR 0231), Theseus added `.edn.gz` timeline `save`/`load` to `bb-agent.repl-trace`. However, Juan Monetta's `flow-storm-flowbook-plugin` goes beyond raw archive save/load: it bridges time-travel debugging and literate documentation via:
1. **`clojure.datafy/datafy` serialization** so rich runtime objects (exceptions, namespaces, classes) preserve structure instead of collapsing to opaque strings.
2. **Annotated interactive HTML Flowbooks** with clickable `goto(idx)` time-travel links that jump straight to specific execution coordinates.
3. **Shareable, replayable debugging narratives** for post-mortems, code reviews, and agent handoffs.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs | `flow-storm-flowbook-plugin` | Theseus `v2.30.0` | Theseus `v2.31.0` (`repl_flowbook`) |
|---|---|---|---|---|
| `.edn.gz` timeline save/load | No | Yes (multi-file `.edn` dir) | Yes (single `.edn.gz`, `0600`) | Yes + **`clojure.datafy/datafy` pre-walk** |
| Narrative chapter annotations (`:notes` / `:idx`) | No | Manual HTML editing | No | **Yes (`:notes [{:idx :title :note}]`)** |
| Self-contained interactive HTML Flowbook (`goto(idx)`) | No | Yes (requires FlowStorm UI host) | No | **Yes (100% standalone offline `.html`, zero CDN, clickable `goto(idx)`, call-tree, inspector, hotspot stats, live frame diff)** |
| Portable Markdown Flowbook (`.md`) | No | No | No | **Yes (GFM chapters, stats table, call-tree, snippets)** |
| Secret redaction before export | No | No | `.edn.gz` only | **Yes (`session/redact-secrets` on `.edn.gz`, `.html`, and `.md`)** |
| CLI renderer (`bb flowbook <in.edn.gz>`) | No | UI button only | No | **Yes (`bb flowbook` + `repl_eval {:action "trace" :op "flowbook"}`)** |

### Complexity vs. Utility Matrix

| Dimension | Score (1–10) | Rationale |
|---|---|---|
| Utility | **9 / 10** | Turns any traced bug/pipeline into a clickable, shareable HTML/MD literate debugging notebook (viewable in any browser or uploaded via Telegram) |
| Complexity | **2.5 / 10** | One pure leaf module `src/bb_agent/repl_flowbook.clj` (~220 LOC) + 20-line wiring in `repl_trace.clj` & `bb.edn`; zero new deps, zero npm, zero Web Deck server |
| Security / Risk | **1 / 10** | Strict HTML entity escaping (`html-escape`), mandatory `session/redact-secrets`, `0600` file perms, zero external scripts or network calls |

## 3. Decision

1. Upgrade `edn-safe` in `src/bb_agent/repl_trace.clj` to apply built-in `clojure.datafy/datafy` on non-primitive, non-collection values before falling back to `{:unreadable ... :preview ...}`.
2. Add `src/bb_agent/repl_flowbook.clj`:
   - `render-markdown` & `render-html` (pure functions turning `{:title :notes :frames}` into secret-redacted GFM Markdown or standalone interactive HTML with `goto(idx)` time-travel navigation, call-tree filter, value inspector, hotspot stats, and interactive frame-to-frame diff).
   - `export-flowbook!` (writes `.html` or `.md` based on `:format` / file extension, `0600` perms, optional companion `.edn.gz`).
   - `-main` wired as `bb flowbook <in.edn.gz> [--out <file.html|file.md>] [--title "..."]`.
3. Wire `:op "flowbook"` into `bb-agent.repl-trace/handle-trace!` (`repl_eval {:action "trace" :op "flowbook" :file ... :title ... :notes [...]}`).

## 4. Verification Plan
- **Unit suite:** `test/bb_agent/repl_flowbook_test.clj` (registered in `bb.edn` `:requires` + `t/run-tests`, `290/290`) covering:
  - `clojure.datafy/datafy` serialization of `ExceptionInfo` inside saved timelines.
  - Standalone interactive HTML Flowbook generation (`goto(idx)`, chapter bookmarks, XSS escaping, secret redaction, hotspot stats).
  - Markdown Flowbook generation and live `repl_eval {:action "trace" :op "flowbook"}` export + `bb flowbook` CLI from `.edn.gz`.
- **Chaos probe:** `:repl-flowbook-exports-datafied-redacted-interactive-html-and-md` in `src/bb_agent/chaos_probes_v196.clj` (`266/266`).
