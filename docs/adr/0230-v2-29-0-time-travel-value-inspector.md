# ADR 0230 — Programmable Time-Travel Value Inspector & Structural Timeline Diffs (`repl_eval` `action: "trace"`, `v2.29.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + FlowStorm (`flow-storm.api`), CIDER (`cider/toggle-trace-var`), Portal, `clojure-mcp`

## 1. Context & Problem Statement

In `v2.28.0` (ADR 0229), Theseus gained structural `clojure.data/diff` diagnostics on failing `repl_eval` test assertions. That solves *static* assertion failures, but when debugging a multi-step data pipeline, state machine, or subtle transformation bug, the agent still lacks **time-travel visibility** into how values evolved across function calls:
- `tap>` (`taps`) requires editing source code to plant manual `(tap> ...)` calls and strips values down to flat 1,000-char strings (cannot drill into nested paths or diff two historical snapshots).
- Printing logs pollutes stdout, loses call-tree hierarchy (`:parent-idx` / `:depth`), and forces re-execution on every inspection question.
- FlowStorm solves this on the JVM via ClojureStorm bytecode instrumentation + a JavaFX UI, but requires a custom Clojure compiler fork and heavy JVM dependencies incompatible with Babashka's zero-dep standalone binary.

## 2. Rich Hickey Gap Analysis

### Feature-Set Comparison

| Capability | OpenCrabs | `clojure-mcp` | CIDER `toggle-trace-var` | FlowStorm (`flow-storm.api`) | Theseus `v2.28.0` | Theseus `v2.29.0` (`repl_trace`) |
|---|---|---|---|---|---|---|
| Live non-invasive var/ns instrumentation | No | Manual eval | Yes (prints to stdout) | Yes (ClojureStorm / `#trace`) | No (`tap>` requires edit) | **Yes (`alter-var-root`, idempotent, lossless `untrace`)** |
| Total-order execution timeline (`:idx`, `:parent-idx`, `:depth`, `:ms`) | No | No | Flat stdout only | Yes (`total-order-timeline`) | No | **Yes (512-frame bounded ring buffer in nREPL)** |
| Historical value path drilling (`get-in` / `:keys` / `:meta`) | No | No | No | Yes (Value Inspector + `datafy`) | No | **Yes (`:op "inspect"` `:idx` + `:path` + `:field`)** |
| Pin historical value into live REPL var | No | No | No | Yes (def in REPL) | No | **Yes (`:def "var-name"` on historical frame/path)** |
| **Time-travel structural diffs between any two points in time** | No | No | No | Yes (Inspector diff) | Test-fail only | **Yes (`:op "diff"` `from_idx`↔`to_idx` or single-frame `arg0`↔`ret` via `clojure.data/diff`)** |
| One-shot trace-run-restore (zero lingering instrumentation) | No | No | No | Manual start/stop | No | **Yes (`:op "run"` auto-untraces in `finally`)** |
| Zero new dependencies / Babashka standalone compatible | N/A | Needs nREPL | Needs `cider-nrepl` | Needs ClojureStorm + JavaFX | Yes | **Yes (100% built-in Babashka)** |

### Feature Differences Explained
1. **FlowStorm** provides omniscient expression-level recording via a patched Clojure compiler (`ClojureStorm`) and a programmable `flow-storm.api` + GUI. Its core ideas — total-order timelines, raw value retention for lazy path inspection, pinning historical values into the REPL, and value diffing — are extraordinary, but its compiler-patch + JavaFX delivery model cannot run inside Babashka.
2. **CIDER `toggle-trace-var`** uses `alter-var-root` to wrap vars, but only prints flat text to stdout — values are discarded immediately after printing, so you cannot drill into nested keys or diff two frames after the fact.
3. **OpenCrabs & `clojure-mcp`** have no native time-travel recording, timeline querying, or historical value diffing.
4. **Theseus `v2.29.0`** brings FlowStorm's programmable time-travel model natively to Babashka with zero dependencies: lossless `alter-var-root` var/namespace wrapping, a 512-frame in-session timeline retaining live Clojure values, deep `:path` inspection + `:def` pinning, structural `clojure.data/diff` across any two timeline indices (or single-frame input→output), and a one-shot `:op "run"` that auto-restores all wrapped vars in `finally`.

### Benefits & Trade-Offs

| Option | Benefits | Trade-Offs |
|---|---|---|
| **A. Babashka-native `alter-var-root` timeline + value inspector + `clojure.data/diff` (`repl_trace.clj`) (Chosen)** | Zero new deps; works in any live `repl_eval` session; `0 ns` overhead when untrace/idle; retains live Clojure values for arbitrary `:path` drilling, `:def` pinning, and cross-time `clojure.data/diff`; one-shot `:op "run"` leaves zero dirty state | Captures function call/return/throw boundaries (not every sub-expression inside a `let` body like ClojureStorm's compiler patch); bounded to 512 frames in memory to prevent OOM |
| **B. AST-rewriting `#trace` macro instrumenting every sub-form** | Sub-expression granularity | Fragile on `recur` in tail position, macros, and `loop` bindings; high complexity & risk of altering control flow |
| **C. External FlowStorm dependency** | Full GUI & ClojureStorm | Violates Rule 19 (zero new deps) and incompatible with Babashka SCI runtime |

### Complexity vs. Utility Matrix

| Dimension | Score (1–10) | Rationale |
|---|---|---|
| Utility | **9.5 / 10** | Unlocks FlowStorm-class time-travel inspection, path drilling, REPL pinning, and cross-time structural diffs in 1–2 tool calls |
| Complexity | **3 / 10** | One self-contained ~220-LOC module (`src/bb_agent/repl_trace.clj`) wired cleanly into `repl.clj` and `tools.clj` |
| Latency / Safety Risk | **1 / 10** | `0 ns` overhead on uninstrumented vars; bounded 512-frame ring prevents memory leaks; `originals` map guarantees idempotent wrap & lossless `untrace`; exceptions re-thrown identically |

## 3. Recommendation & Weighted Verdict

- **Weights:** Power/New Capabilities (40%) + Simplicity/Zero-Dep Fit (30%) + Speed/Safety (30%).
- **Verdict:** Ship **Option A** (`src/bb_agent/repl_trace.clj`) as `repl_eval {:action "trace" :op ...}` with 7 cohesive operations:
  1. `trace`: instrument a qualified var (`ns/fn`) or all public non-macro fn vars in a namespace (`ns`).
  2. `untrace`: restore one var, one namespace, or all traced vars (`target` omitted).
  3. `run`: one-shot trace `:target` → evaluate `:code` → auto-untrace in `finally` (unless `:keep? true`) → return value + recorded frame summary.
  4. `timeline`: query total-order recorded frames with optional `:fn`, `:query`, `:only_errors`, `:from_idx`, `:to_idx`, `:limit`.
  5. `inspect`: deep time-travel value inspection at `:idx` (`:field` `:ret`|`:args`|`:error`, optional `:path` vector for `get-in`/nth navigation, optional `:def` to pin live into the REPL).
  6. `diff`: structural `clojure.data/diff` between any two points in time (`:from_idx` + `:to_idx`, optional `:field` and `:path`), or single-frame input→output diff (`:idx` alone diffs `(first args)` vs `ret`).
  7. `clear` / `status`: clear the timeline buffer or inspect active traced vars & frame counts.

## 4. Verification Plan
- **Unit suite:** `test/bb_agent/repl_trace_test.clj` (registered in `bb.edn` `:requires` + `t/run-tests`) covering:
  - One-shot `run` on a multi-step pipeline recording call-tree `:parent-idx` & `:depth` and auto-restoring vars afterward.
  - `timeline` filtering (`:fn`, `:only_errors`), exception recording + faithful re-throw.
  - `inspect` deep `:path` drilling into nested maps/vectors + `:def` pinning into the live REPL.
  - `diff` across two timeline frames (`from_idx` ↔ `to_idx`) AND single-frame `arg0` ↔ `ret` diff.
  - Idempotent `trace` (no double-wrapping) + lossless `untrace` + `clear` + `status`.
- **Chaos probe:** `:repl-trace-records-timeline-inspects-paths-pins-and-diffs-across-time` in `src/bb_agent/chaos_probes_v196.clj` (`264/264`).
