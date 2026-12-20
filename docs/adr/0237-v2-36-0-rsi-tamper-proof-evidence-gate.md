# ADR 0237 — Tamper-Proof RSI Evidence Gate: SHA-256 Receipt-Chain Verification Inside `rsi_evidence` & `rsi/analyze` (`v2.36.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Benchmark Bar:** OpenCrabs + Anti-Reward-Hacking RSI Loops (`AIDE2`, `Current`)

## 1. Context & Rich Hickey Gap Analysis

In `v2.34.0` (ADR 0235), `bb-agent.action-receipts` gained SHA-256 hash-chaining (`:receipt/prev-hash` → `:receipt/hash`) and `verify-chain`. However, `rsi_evidence` and `rsi/analyze` still trusted `read-receipt-sample` purely on valid JSON + integer `:at` — meaning a tampered receipt ledger (e.g., flipping `"ok?":false` → `"ok?":true` to fake a post-fix improvement delta) would still pass `:receipt-source-complete?` and let RSI claim an unverified win.

| Capability | OpenCrabs | Theseus `v2.35.0` | Theseus `v2.36.0` |
|---|---|---|---|
| SHA-256 hash-chained receipts | No | Yes (`bb receipts verify`) | Yes |
| Fail-closed RSI evidence gate on tampered chain | No | **No** (checked JSON + `:at` only) | **Yes (`:receipt-chain-tampered`, `:complete? false`)** |
| Automatic `:receipt-integrity` alert in `rsi/analyze` | No | **No** | **Yes (surfaces tampered chain before trusting deltas)** |

## 2. Decision

1. **`src/bb_agent/action_receipts.clj` (`read-receipt-sample`):** Run `verify-chain` once per sample read, returning `:chain-ok?`, `:chain-breaks`, and setting `:complete?` to `(and (:ok? chain) (every? ... rows))`.
2. **`src/bb_agent/rsi_evidence.clj` (`coverage-for`, `measure`, `snapshot-fn`):** Propagate `:receipt-chain-ok?` and surface explicit `:receipt-chain-tampered` status whenever `(false? receipt-chain-ok?)`, preventing `compare-digests` from claiming `:resolved`/`:improved` on tampered ledgers.
3. **`src/bb_agent/rsi.clj` (`analyze`):** Emit a `:receipt-integrity` opportunity whenever `(false? (:ok? (receipts/verify-chain)))`.

## 3. Verification Plan
- **Unit suite:** Add `rsi-evidence-fails-closed-and-alerts-on-tampered-receipt-chain` in `test/bb_agent/rsi_empirical_test.clj`.
- **Chaos probe:** Add `:rsi-evidence-blocks-tampered-receipt-chain-and-surfaces-integrity-alert` in `src/bb_agent/chaos_probes_v196.clj` (`273/273`).
