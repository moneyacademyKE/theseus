# ADR 0122: `v1.109.0` — Full REPL-Driven Development (Persistent nREPL Sessions, Live Introspection & `tap>`, Millisecond `:reload`/`test-var`, and Structural `clj_edit`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Release:** `v1.109.0`
- **Benchmark Bar:** OpenCrabs + ClojureMCP (`bhauman/clojure-mcp`) + Calva Backseat Driver (`BetterThanTomorrow/calva-backseat-driver`) (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

## Context

In `v1.5.1` (see `docs/audits/repl-driven-development-gap-analysis-2026-11-27.md`), Theseus shipped an initial RDD foundation: `edamame` syntax validation, raw bencode nREPL transport when `.nrepl-port` already existed, and a turn-level `:repl/enforce` gate.

However, auditing the live `v1.108.0` implementation (`src/bb_agent/repl.clj`, `src/bb_agent/tool.clj`, `src/bb_agent/tool/bb_eval.clj`) exposed **6 structural gaps** between that foundation and true Clojure / Rich Hickey REPL-Driven Development:

1. **No persistent nREPL session or managed REPL lifecycle:** `nrepl-eval` opened a fresh TCP socket per call with no nREPL `clone` session ID (`*1`, `*2`, `*e`, `in-ns`, and scratch `def`s did not persist cleanly per Theseus session), and when no `.nrepl-port` existed it fell back to cold-spawning `bb -e` subprocesses (a stateless script runner, not a REPL).
2. **No live `:reload` + millisecond single-var test loop:** After editing a `.clj` file, agents still shelled out to cold `bb test:...` instead of `(require 'ns :reload)` + `(clojure.test/test-var #'ns/the-test)` inside the live REPL (`<5 ms`).
3. **No live introspection or `tap>` capture:** No first-class REPL ops for `doc`, `source`, `dir`, `apropos`, `meta`, `*e`/`ex-data`, or capturing `tap>` values from running code.
4. **No structural form-level Clojure editing:** `edit_file` remained line/substring patching rather than top-level form replacement/insertion/deletion by symbol name.
5. **Rubber-stamp `:repl/enforce` gate without post-edit reload verification:** `repl-gate-blocked?` only checked `(zero? @evals)` once per turn; nothing verified post-edit that the edited namespace still loaded cleanly in the live REPL.
6. **Env-sanitization gap in `repl.clj` fallback:** `repl.clj`'s `bb -e` fallback did not pass `process/sanitized-shell-env` (unlike `bb_eval` and `shell`).

## Rich Hickey Gap Analysis

### Feature Comparison vs Reference Harnesses

| Capability | ClojureMCP / Calva Backseat Driver | OpenCrabs (Bar) | Theseus `v1.108.0` | Theseus `v1.109.0` (Target) |
|---|---|---|---|---|
| **Managed Persistent nREPL Server + `clone` Sessions** | Connects to external running nREPL with sticky session | External process / MCP | One-shot TCP socket (no `clone`); cold `bb -e` fallback | Auto-discovers `.nrepl-port` OR auto-starts managed per-workspace `bb nrepl-server 127.0.0.1:0` with sticky `clone` session IDs per `[cwd session-id]`, `sanitized-shell-env`, and clean shutdown/restart |
| **Live `:reload` & Single-Var `test-var`** | Evaluates `require :reload` + `test-var` in live REPL | Cold shell test runs | Cold `bb test:...` shell runs | First-class `repl_eval` actions (`"reload"`, `"test"`) executing in `<5 ms` inside the live nREPL session with structured `{:pass :fail :error :test}` counts |
| **Live Introspection & `tap>` Ring Buffer** | `doc`, `source`, `apropos`, `tap>` via nREPL | Static file grep | Static file grep | First-class `"inspect"` (`doc`/`source`/`dir`/`apropos`/`meta`/`last-error`) and `"taps"` / `"clear-taps"` backed by a bounded `add-tap` ring buffer installed in the live session |
| **Structural Form-Level Clojure Editing** | `rewrite-clj` / LSP structural edits | Line/text patch | Substring `edit_file` + `edamame` parse check | Zero-dependency `clj_edit` tool powered by Babashka's built-in `edamame.core` exact `{:row :col :end-row :end-col}` spans (`list_forms`, `replace_form`, `insert_after`, `insert_before`, `delete_form`), preserving all comments & formatting |
| **Post-Edit Live Reload Verification** | Manual eval-after-edit | Manual test run | One-bit `:repl/enforce` counter before edit | `clj_edit` (and `write_file`/`edit_file` when a live REPL is active for the workspace) optionally/automatically reloads the edited namespace in the live REPL and reports `:repl/reloaded?` / `:repl/reload-error` immediately |
| **Zero New Dependencies** | Requires JVM/Node MCP + `rewrite-clj` | Rust binary | Zero new deps | **Zero new `bb.edn` dependencies** (uses built-in `bb nrepl-server`, `bencode.core`, `edamame.core`) |

### Benefits & Tradeoffs

| Component | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| `bb-agent.repl-session` (managed `bb nrepl-server` + `clone` session) | True persistent REPL state (`*1`/`*2`/`*e`/`def`/`in-ns`) in every workspace with zero user setup; `<5 ms` evals after first boot. | Spawns a child `bb nrepl-server` process per active workspace if `.nrepl-port` isn't already present. | Hard cap of max 4 managed servers, `sanitized-shell-env`, JVM shutdown hook + explicit `stop-server!` / `restart` action, and graceful fallback to sanitized `bb -e` if server boot fails. |
| `bb-agent.repl-ops` (`reload`, `test`, `inspect`, `taps`) | Replaces slow cold shell test loops and grep guessing with `<5 ms` live runtime feedback and `tap>` capture. | `add-tap` collector must never leak unbounded memory. | Bounded 64-entry ring buffer (`swap! ... #(vec (take-last 64 (conj % v)))`) with `pr-str` clipping per entry. |
| `bb-agent.clj-edit` (`edamame` span editor) | Eliminates paren-count drift and preserves comments/blank lines without adding `rewrite-clj`. | Multiple identically-named top-level forms (e.g. `defmethod`) need disambiguation. | Require exact match or optional `:occurrence` (1-based) and fail closed with exact line numbers when ambiguous; validate replacement + full resulting file with `edamame` before atomic write. |

### Complexity vs Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Dependency Cost | Verdict |
|---|---|---|---|---|
| Persistent managed nREPL server + `clone` sessions (`repl_session.clj`) | 3 | 5 | 0 | **Ship** |
| Live `reload`, `test`, `inspect`, `taps` ops (`repl_ops.clj`) | 2 | 5 | 0 | **Ship** |
| Zero-dep `edamame` structural `clj_edit` tool (`clj_edit.clj`) | 3 | 5 | 0 | **Ship** |
| Post-edit live namespace reload feedback + `sanitized-shell-env` in `repl.clj` | 2 | 4 | 0 | **Ship** |

## Decision

Implement the complete 4-module RDD architecture (`repl_session.clj`, `repl_ops.clj`, `clj_edit.clj`, and upgraded `repl.clj`), wire `clj_edit` and expanded `repl_eval` actions into `tools.clj`, `tool.clj`, `modes.clj`, `policy.clj`, and `approval.clj`, verify via Red/Green TDD (`test/bb_agent/v1109_full_rdd_test.clj`) and 2 new live chaos probes (`bb chaos` → **180 probes**), and ship as **`v1.109.0`**.
