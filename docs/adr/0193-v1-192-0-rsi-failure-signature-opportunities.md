# ADR 0193 — Surface Recurring Failure Signatures in `rsi/analyze` & `rsi/propose!` (`v1.192.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Seam:** `src/bb_agent/rsi.clj`

## Context

Theseus already collects PII-free recurring tool failure signatures (`:failure/key`) in `action_receipts.clj`, renders them in `rsi/write-digest!`, and measures their before/after deltas via `bb rsi evidence --signature` (`v1.185.0`). However, `rsi/analyze` (`src/bb_agent/rsi.clj:320-341`) only inspected aggregate tool failure rates (`>= 20%` of `>= 5` calls), completely ignoring `(:failure-clusters summary)`.

As a result:
- A high-volume tool (e.g., `shell` with 100 calls and 12 errors = `12%`) with 10 identical failures under one signature (`shell:timeout`) stayed invisible to `rsi/analyze`, `rsi/propose!`, and `rsi/cycle!`.
- Even when a tool crossed 20%, the proposal only emitted generic advice ("inspect its handler and what the failures share") instead of naming the recurring signature key and pointing straight to `bb rsi evidence --signature`.

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + Telemetry-Driven Coding Agents)

### Feature Comparison Matrix

| Capability | OpenCrabs | Telemetry-Driven SWE Agents | Theseus Before (`v1.191.0`) | Theseus After (`v1.192.0`) |
| --- | --- | --- | --- | --- |
| Aggregate tool failure rate signal | Tool error ledger | Service-level error rate | `tool-failure-opportunity` (`>= 20%`, `>= 5` calls) | Preserved unchanged |
| Recurring failure-signature promotion | None | Signature clustering → RCA ticket | Computed in `digest` but dropped before `analyze` | Promoted to `:failure-signature` opportunities (`>= 3` hits, top 5) |
| Direct link to before/after verification | None | Trace ID link | Manual lookup | Suggests exact `bb rsi evidence <activation> --signature <key>` |
| PII safety & deterministic replay | N/A | Often sends raw traces to LLM | PII-free `:failure/key` hashes | PII-free `:failure/key` only, injectable `:failure-clusters` for pure tests |

### Benefits & Tradeoffs

- **Benefits:**
  - Closes the dead end between `action_receipts/failure-clusters` and `rsi/propose!` / `rsi/cycle!`, surfacing concentrated defect classes even on high-volume tools below the 20% aggregate rate.
  - Zero new files, zero new dependencies, ~25 LOC in `src/bb_agent/rsi.clj` (staying under 500 LOC).
  - Exact deduplication via `rsi/propose!` (`existing-lines`) prevents nagging if an operator already reviewed a signature.
- **Tradeoffs:**
  - Threshold (`default-min-signature-count = 3`, capped at top 5 signatures) intentionally ignores 1–2 off transient errors to prevent noise in `brain/improvements.md`, and is overridable via `:min-signature-count` in `analyze`.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| LLM summarization over raw error logs | High (latency, cost, PII risk) | Medium | Reject |
| Lower global `tool-flag-rate` from 20% to 5% | Low | Low (floods proposals with noisy aggregate rates) | Reject |
| **Wire existing PII-free `(:failure-clusters summary)` into `rsi/analyze` (`:kind :failure-signature`)** | **Very Low (~25 LOC pure Clojure)** | **High (closes end-to-end empirical RSI loop)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Ignores blank/missing `:failure/key` entries and clusters below `:min-signature-count` (`3`). Respects `rsi/analyze`'s `:min-events` sample gate so tiny ledgers stay blocked.
- **Latency:** Zero additional I/O (`(:failure-clusters summary)` is already loaded by `digest`).

## Decision

Add `failure-signature-opportunities` to `src/bb_agent/rsi.clj` and wire it into `rsi/analyze` (supporting optional `:failure-clusters` and `:min-signature-count` options). Pin the behavior with a regression test in `test/bb_agent/rsi_empirical_test.clj` and a deterministic chaos probe in `src/bb_agent/chaos_probes_ops.clj`.

## Empirical Receipts

- **Baseline (`v1.191.0`):** `rsi/analyze` on a 25-turn ledger where `shell` failed 4/30 calls (13.3% < 20%) with 4 identical `shell:timeout` action receipts returned `0` opportunities (`[]`).
- **After (`v1.192.0`):** Returns `1` `:failure-signature` opportunity naming `"shell:timeout"` (`count=4`), and `rsi/propose!` appends the deduplicated `failure-signature:` proposal to `brain/improvements.md`.
