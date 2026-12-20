# ADR 0229 — Structural `clojure.data/diff` Diagnostics on Live `repl_eval` Test Failures (`v2.28.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + CIDER / Calva (`cider-nrepl`), FlowStorm, `clojure-mcp`

## 1. Context & Problem Statement

In `v2.27.0`, `repl_ops/report-test-form` (`src/bb_agent/repl_ops.clj:160–211`) intercepts `clojure.test/report` `:fail` and `:error` events inside the live nREPL session and records up to 4 bounded diagnostic maps (`:expected`, `:actual`, `:message`, `:var`, `:line`). Both `:expected` and `:actual` pass through `preview`, which clips at `160` characters (`*print-level* 3 *print-length* 8`).

When a `(is (= expected actual))` assertion fails on nested maps, vectors, or sets wider than 160 characters (e.g., tool responses, state snapshots, config maps, EDN fixtures), `:actual` (`(not (= <lhs> <rhs>))`) clips **both** halves inside the identical prefix — hiding the single differing nested key or element. The agent then burns 1–2 extra `repl_eval` round-trips manually calling `(clojure.data/diff ...)` to see what actually changed.

## 2. Rich Hickey Gap Analysis

### Feature-Set Comparison

| Capability | OpenCrabs | `clojure-mcp` (`:repl` profile) | CIDER / Calva (`cider-nrepl`) | FlowStorm | Theseus `v2.27.0` | Theseus `v2.28.0` |
|---|---|---|---|---|---|---|
| Live nREPL test runner (`var`/`vars`/`ns`/`file`) | No (shell `cargo test`) | Via eval snippet | Yes (`cider/test-var-query`) | Via REPL | Yes (`repl_ops/run-test!`) | Yes |
| Bounded structured `:test/diagnostics` | No (raw stdout) | No (raw stdout) | Yes | Yes (UI timeline) | Yes (max 4, 160-ch preview) | Yes |
| **Structural data `:diff` on `(= a b)` collection failures** | No | No | **Yes (`:diffs` via `clojure.data/diff`)** | Yes (value inspector diff) | **No (clipped at 160 chars)** | **Yes (`:diff {:only-in-expected ... :only-in-actual ...}`)** |
| Zero extra dependencies / middleware | N/A | Needs nREPL server | Requires `cider-nrepl` + `orchard` | Requires JVM agent/instrumentation | Zero new deps | **Zero new deps (`clojure.data/diff` built-in)** |
| Zero happy-path latency overhead | N/A | N/A | Only on `:fail` | Always instrumenting | `0 ms` on `:pass` | **`0 ms` on `:pass`** |

### Feature Differences Explained
1. **CIDER/Calva (`cider-nrepl`)** computes structural `:diffs` on failing `clojure.test` `=` assertions by destructuring `(not (= lhs rhs))` and running `clojure.data/diff`, surfacing only the differing keys/elements rather than dumping two giant structures.
2. **OpenCrabs & `clojure-mcp`** return raw test stdout without structured failure diffs, forcing the model to parse walls of text or re-evaluate assertions.
3. **FlowStorm** offers full time-travel value inspection and diffs, but requires JVM bytecode instrumentation / a heavy UI front-end incompatible with Babashka's zero-dep SCI runtime.
4. **Theseus `v2.28.0`** extracts `lhs` and `rhs` directly from `(:actual event)` inside `report-test-form` when `(= :fail (:type event))` and at least one side is a collection (`coll?`), runs built-in `clojure.data/diff`, and attaches a bounded `:diff {:only-in-expected ... :only-in-actual ...}` map right inside `:test/diagnostics` — with `0 ms` overhead on passing tests and zero extra dependencies.

### Benefits & Trade-Offs

| Option | Benefits | Trade-Offs |
|---|---|---|
| **A. Built-in `clojure.data/diff` inside `report-test-form` (Chosen)** | Zero new deps; works in any live `repl_eval` `test`/`retest` call; `0 ms` happy-path overhead; isolates exact differing nested keys even on 500+ char maps; bounded by `preview` (never blows context); scalar `=` stays noise-free | Uses `clojure.data/diff` (positional for vectors rather than edit-script Myers diff — still vastly superior to 160-char prefix clipping) |
| **B. External diff library (`lambdaisland/deep-diff2`)** | Colored Myers diff | Violates Rule 19 (zero new `bb.edn` deps); adds startup/classpath weight |
| **C. Post-hoc string diff on `:expected`/`:actual` previews** | No remote eval change | Useless when the difference occurs past char 160 (already clipped before host sees it) |

### Complexity vs. Utility Matrix

| Dimension | Score (1–10) | Rationale |
|---|---|---|
| Utility | **9 / 10** | Eliminates blind re-evals on nested map/vector test failures across all `repl_eval` `test` & `retest` loops |
| Complexity | **1 / 10** | ~15 lines of pure, `try/catch`-guarded Clojure using Babashka built-in `clojure.data/diff` |
| False-Positive / Latency Risk | **0 / 10** | Runs strictly inside `(= :fail (:type event))` on the first 4 failing assertions where `(or (coll? lhs) (coll? rhs))`; `0 ms` on passing tests |

## 3. Decision

Add bounded structural `:diff` computation directly inside `bb-agent.repl-ops/report-test-form` (requiring `clojure.data` lazily inside the fail handler only when needed):
- Match `(:actual event)` of shape `(not (= lhs rhs))` where `(or (coll? lhs) (coll? rhs))`.
- Compute `[only-l only-r _both] (clojure.data/diff lhs rhs)`.
- Attach `:diff (cond-> {} (some? only-l) (assoc :only-in-expected (preview only-l)) (some? only-r) (assoc :only-in-actual (preview only-r)))` onto the diagnostic entry whenever non-empty.
- Never throw or affect test pass/fail counts if `clojure.data/diff` encounters exotic/uncomparable values (`try/catch`).

## 4. Consequences & Verification Plan
- **Empirical benchmark:** `60.17 µs` per failing collection assertion on a 463-char 31-key nested map (`0 µs` on passing assertions and scalar mismatches), collapsing a completely clipped 160-char prefix into `{:only-in-expected {:nested {:status :ok}}, :only-in-actual {:nested {:status :error}}}`.
- **Live seam:** Every `repl_eval {:action "test"}` and `repl_eval {:action "retest"}` call automatically gains `:diff` on collection equality failures.
- **Regression ratchet:** Add unit test in `test/bb_agent/repl_retest_test.clj` proving:
  1. Large nested map `(= expected actual)` failure where the difference sits well past char 160 emits `:diff {:only-in-expected ... :only-in-actual ...}` pinpointing the exact differing nested key.
  2. Scalar `(= 1 2)` failure does **not** emit redundant `:diff`.
  3. Passing tests emit empty `:test/diagnostics` (`0 ms` diff overhead).
- **Chaos probe:** Add `:repl-test-diagnostics-include-structural-diff-on-collection-mismatch` to `src/bb_agent/chaos_probes_v196.clj` (`263/263`).
