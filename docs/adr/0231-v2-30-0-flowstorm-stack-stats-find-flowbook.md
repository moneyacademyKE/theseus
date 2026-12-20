# ADR 0231 — Full Programmable FlowStorm Parity: `stack`, `stats`, `find`, Multi-Thread Attribution & Flowbook `.edn.gz` Save/Load (`v2.30.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + FlowStorm (`flow-storm.api`, `flow-storm-flowbook-plugin`)

## 1. Context

In `v2.29.0` (ADR 0230), Theseus shipped `src/bb_agent/repl_trace.clj` with live var/ns instrumentation (`trace`/`untrace`/`run`), total-order `timeline`, deep `:path` value `inspect` + `:def` pinning, and cross-time `clojure.data/diff`. Five high-leverage FlowStorm capabilities remained:
1. Causal call-stack reconstruction (`stack-for-frame`).
2. Per-function hotspot & error profiling (`fn-call-stats`).
3. Live Clojure predicate search over raw unclipped recorded values (`find-fn-call-entry`).
4. Multi-thread attribution (`:thread`) across `future` / JDK 25 Virtual Threads.
5. Persistent `.edn.gz` Flowbook recording `save`/`load` for post-mortem & cross-session replay.

## 2. Decision

Extend `bb-agent.repl-trace` (`repl_eval {:action "trace"}`) with zero new dependencies:
- **Multi-thread `:thread` field:** Stamp `(.getName (Thread/currentThread))` on every recorded frame and include it in `frame-summary`; accept optional `:thread` substring filter on `:op "timeline"`.
- **`:op "stack"` (`:idx N`):** Walk `:parent-idx` from frame `N` back to root (cycle-guarded, max depth 64) and return ordered root → target causal chain with each frame's summary.
- **`:op "stats"`:** Aggregate recorded timeline frames by `:fn` into `:calls`, `:errors`, `:total-ms`, `:mean-ms`, `:p95-ms`, `:max-ms`, sorted by `:total-ms` descending.
- **`:op "find"` (`:code` predicate, optional `:limit`):** Pre-validate `:code` as a single Clojure form via `edamame`, evaluate it as a predicate `(pred frame)` against every raw in-memory frame (guarded per-frame so a predicate throw on one frame never aborts the scan), and return matching frame summaries.
- **`:op "save"` / `:op "load"` (`:file`):** Serialize the recorded timeline (normalized to safe readable EDN primitives, bounded & secret-redacted via `session/redact-secrets`) into a GZIP `.edn.gz` Flowbook file (`0600`), and reload any saved Flowbook `.edn.gz` back into `theseus.repl.trace/timeline` so `timeline`/`stack`/`stats`/`inspect`/`diff`/`find` operate identically on replayed traces.

## 3. Complexity vs. Utility & Verification
- **LOC:** Keeps `src/bb_agent/repl_trace.clj` under the 500-LOC ceiling (`~455` LOC) with zero new dependencies and `0 ns` overhead when uninstrumented.
- **Tests:** Expand `test/bb_agent/repl_trace_test.clj` covering `stack`, `stats`, `find` (predicate over unclipped nested values), multi-thread `:thread` capture (`future`), and Flowbook `save` → `clear` → `load` → `diff`/`stack` round-trip with secret redaction.
- **Chaos:** Add `:repl-trace-stack-stats-find-threads-and-flowbook-save-load` in `src/bb_agent/chaos_probes_v196.clj` (`265/265`).
