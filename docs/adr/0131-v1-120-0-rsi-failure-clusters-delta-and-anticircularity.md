# ADR 0131 — Empirical RSI Loop Closure: Persistent Failure-Signature Clustering, Before/After Digest Deltas & Anti-Circularity Eval Guard (`v1.120.0`)

- **Date:** 2026-12-13
- **Status:** Accepted
- **Release:** `v1.120.0`
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement) (4-Pillar Rotation)
- **Benchmark Bar:** OpenCrabs + AIDE / SWE-agent / orthogonal anti-circularity RSI harnesses (`AGENTS.md` Rule 20)

---

## 1. Problem Statement

Auditing `bb-agent.action-receipts`, `bb-agent.eval-harness`, `bb-agent.autonomy-wiring`, and `bb-agent.rsi` uncovered three structural gaps that leave Theseus's RSI loop partially blind:

1. **Failure signatures vanish after each turn (`action_receipts.clj` + `autonomy_wiring.clj`):** `action-receipts/failure-key` normalizes error messages into PII-free `tool:<16-hex>` hashes, but `doom-loop` only uses it ephemerally within one turn. `append-receipt!` never persisted `:failure/key` to `state/receipts/YYYY-MM.jsonl`, and there was no `failure-clusters` reader to rank recurring failure classes across sessions.
2. **Circularity / Goodhart reward-hacking hole in `eval-harness/compare-runs`:** `compare-runs` only iterated over `candidate` case IDs. If an RSI iteration dropped 5 failing baseline cases so `pass-rate` rose from `50%` to `100%`, `compare-runs` returned `:newly-failing []`, `:pass-rate-delta +0.5`, and **`:regression? false`** — silently rewarding test-space shrinkage.
3. **No empirical before/after delta comparator in `rsi.clj`:** `rsi/digest` reported a point-in-time snapshot (`tool -> calls/ok/fail`), with no pure comparator (`compare-digests`) to measure whether a change actually reduced per-tool failure rates or eliminated specific failure-signature keys.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Baseline) | AIDE / Self-Improving Harnesses | Theseus (`v1.119.0`) | Theseus (`v1.120.0` Target) |
| :--- | :--- | :--- | :--- | :--- |
| **Persistent PII-free failure signatures** | Raw tool error logs | Per-run error-line injection | Ephemeral in `doom_loop.clj` only; omitted from `receipts/*.jsonl` | Persisted `:failure/key` on every failed receipt in `0600` monthly JSONL + `action-receipts/failure-clusters` |
| **Anti-circularity eval gating** | Manual test review | Held-out non-co-evolved test set | `compare-runs` blind to dropped baseline cases | `compare-runs` detects `:dropped-cases`, sets `:circularity-risk? true` and `:regression? true` |
| **Empirical before/after RSI delta** | Manual diffing | Benchmark score delta | Point-in-time `rsi/digest` only | Pure `rsi/compare-digests` computing per-tool failure-rate deltas + failure-signature delta (`:resolved`, `:regressed`, `:new`) |
| **RSI digest failure-signature visibility** | Tool counts only | Error summary | Tool counts only | `rsi/digest` + `write-digest!` surface top recurring `:failure-clusters` |

### 2.2 Benefits & Tradeoffs

| Design Choice | Benefit | Tradeoff / Risk | Mitigation |
| :--- | :--- | :--- | :--- |
| **Persist only hashed `:failure/key` (never raw error text) in `receipts/*.jsonl`** | Zero PII/secret leakage in `0600` JSONL logs; constant ~25-byte overhead per failed receipt | Hash alone doesn't show raw stack trace | Pairs cleanly with `:tool` + `:session/id` + `state/evals/trajectories/` when deep debugging is needed |
| **Fail-closed `:dropped-cases` in `eval-harness/compare-runs`** | Makes Goodhart test-space shrinkage mathematically impossible to pass as an improvement | Intentional case removal requires updating baseline | Explicit baseline refresh is the right discipline; accidental or agent-driven drops must always block |
| **Pure `rsi/compare-digests` over data maps** | Zero I/O, deterministic, composable across CLI, scheduled RSI cycles, and goal verification | Requires two digest maps (before/after) | Works directly on `rsi/digest` output maps with zero schema translation |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Implementation Complexity | Runtime Overhead | Maintenance Cost | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **A. Separate SQLite telemetry DB for failures** | High (schema migrations, new lock contention) | Medium | High | Medium | **Reject** — unnecessary machinery |
| **B. LLM-based failure log clustering** | High (token cost, nondeterminism) | High | High | Medium | **Reject** — violates empirical determinism |
| **C. Persist `:failure/key` in existing JSONL receipts + `failure-clusters` + `compare-digests` + `:dropped-cases` guard** | **Low (~120 LOC across 4 existing seams, 0 new deps)** | **Sub-millisecond** | **Very Low** | **Very High** | **Adopt (`v1.120.0`)** |

### 2.4 False-Positive & Latency Risk Check

- **Zero overhead on healthy tool calls:** `append-receipt!` only computes `failure-key` when `(false? (:ok? entry))`.
- **Corrupt JSONL resilience:** `load-receipts` skips malformed JSONL lines with a single `*err*` warning (no crash, no `empty-catch`).
- **Backwards compatibility:** Existing `eval-harness/compare-runs` callers see all existing keys (`:newly-failing`, `:token-inflations`, `:pass-rate-delta`, `:regression?`) plus additive `:dropped-cases` and `:circularity-risk?`.

---

## 3. Architecture & Live Wiring

1. `src/bb_agent/action_receipts.clj`:
   - Extend `append-receipt!` to persist `:failure/key` (using explicit `:failure/key` or computing `(failure-key (keyword (or (:tool entry) "unknown")) (:error entry))` when `(false? (:ok? entry))` and `:error` is non-blank).
   - Add `load-receipts` and `failure-clusters` (`[{:failure/key :tool :count :first-at :last-at}]`, sorted by `:count` desc).
2. `src/bb_agent/autonomy_wiring.clj` (< 500 LOC):
   - Pass `:error` from failed tool results into `action-receipts/append-receipt!` inside `post-tool-pipeline`.
3. `src/bb_agent/eval_harness.clj` (< 500 LOC):
   - Add `:dropped-cases` and `:circularity-risk?` detection to `compare-runs` and include `(seq dropped-cases)` in `:regression?`.
4. `src/bb_agent/rsi.clj`:
   - Attach `:failure-clusters` to `rsi/digest` and render `## Top Failure Signatures` in `write-digest!`.
   - Add pure `rsi/compare-digests [before after]` returning per-tool failure-rate deltas and failure-signature deltas.
5. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **196 → 198 probes** (`:eval-harness-blocks-dropped-cases-circularity`, `:rsi-failure-clusters-and-compare-digests-track-real-deltas`).

---

## 4. Empirical Verification Receipts (Measured)

- **Hot-path latency:**
  - `action-receipts/failure-clusters` (50 JSONL receipts, 50-iter mean): **`0.557 ms/call`**
  - `eval-harness/compare-runs` (20 cases with `:dropped-cases` guard, 200-iter mean): **`0.016 ms/call`**
  - `rsi/compare-digests` (200-iter mean): **`0.005 ms/call`**
- **PII-free receipt persistence:** Raw `/Users/...` paths and line numbers never appear in `state/receipts/*.jsonl`; identical failure classes collapse into one `tool:<16-hex>` cluster.
- **Anti-circularity enforcement:** Dropping a failing baseline case flags `:dropped-cases ["c2"]`, `:circularity-risk? true`, and `:regression? true` even when nominal `pass-rate` rises from `0.5` to `1.0`.
- **Module sizes:** `action_receipts.clj` (`161 LOC`), `eval_harness.clj` (`268 LOC`), `rsi.clj` (`423 LOC`), `autonomy_wiring.clj` (`492 LOC`, `< 500`).
