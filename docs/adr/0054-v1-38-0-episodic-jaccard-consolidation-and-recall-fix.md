# ADR 0054 — `v1.38.0`: Episodic Jaccard Consolidation, Sleep-Like Self-Heal Hygiene & Live Recall Injection Fix

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.38.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source agent memory harnesses (Letta, Mem0, Graphiti, Cognee) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 episodic memory research (Letta/Mem0/Graphiti/Cognee) paired with a full file read of `src/bb_agent/episodic.clj` and `src/bb_agent/autonomy_wiring.clj` (`AGENTS.md` Rule 4) exposed two high-impact gaps:

1. **Silent Live Recall Injection Bug (`autonomy_wiring.clj`):** `episodic/pack-context` returns a `String` (`"[Episodic Memory]\n- ..."`), while `autonomy_wiring/prepare-turn` read `(:text ep-packed)` — which evaluated to `nil` on a `String`! As a result, live episodic memory recall was silently skipped on every turn.
2. **Missing Near-Duplicate Consolidation & Sleep-Like Decay (`episodic.clj` + `self_heal.clj`):** `episodic/remember!` only deduplicated by exact normalized SHA-256 hash, so near-identical paraphrases (e.g. minor punctuation or phrasing drift) accumulated unboundedly. Moreover, `episodic/archive-stale!` was never wired into `self_heal/heal!`, so unpinned `:working` memories never aged out into `:archival` automatically on boot or `bb heal --apply`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (Letta, Mem0, Graphiti, Cognee) | Theseus `v1.37.0` | Gap & Impact |
|---|---|---|---|
| Live episodic context injection | Recalled memories injected into turn prompt within token budget | `(:text ep-packed)` on String returned `nil` in `prepare-turn` | Live turns received zero episodic recall despite store being populated |
| Near-duplicate memory deduplication | Jaccard / semantic consolidation merging overlapping memories | Exact SHA-256 hash match only in `remember!` | Paraphrased lessons accumulate and crowd out recall slots |
| Automatic sleep-like decay & archival | Periodic background consolidation demoting stale working facts | `archive-stale!` existed but was never called by `self_heal/heal!` | `:working` tier grew indefinitely across weeks |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Fix `prepare-turn` string handling & omit bare header when store is empty** | Immediately restores live episodic recall on every non-shared turn; zero bloat when no memories match | Adds ~200–2400 chars to turn system addendum only when relevant memories exist |
| **Pure token `jaccard-similarity` + `episodic/consolidate!` wired into `self_heal/heal!`** | Zero LLM calls, 0ms local execution, preserves audit trail via `:superseded-by`, never deletes pinned `:core` invariants | Lexical Jaccard catches high-overlap paraphrases (≥0.8) but not zero-overlap synonyms (acceptable under zero-new-deps rule) |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| Fix `prepare-turn` episodic recall injection bug | 1 | 5 | 5 | **SHIP in `v1.38.0`** |
| `jaccard-similarity` + `episodic/consolidate!` wired into `self_heal/heal!` | 2 | 5 | 5 | **SHIP in `v1.38.0`** |
| External Qdrant / Neo4j temporal graph daemon | 5 | 4 | 1 | **DEFER** (violates zero-new-deps / zero-daemon simplicity) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/episodic.clj`:**
   - Add pure `jaccard-similarity [a b]` over `tokenize`.
   - Add `consolidate! [opts]` that runs `archive-stale!` and supersedes older near-duplicate active memories (Jaccard ≥ `:threshold`, default `0.8`, same tier, non-pinned older duplicate), merging tags and access counts and returning `{:archived n :deduplicated m}`.
2. **`src/bb_agent/autonomy_wiring.clj`:**
   - Fix `prepare-turn` to pass `{:budget-chars 2400}` to `episodic/pack-context`, extract non-empty recalled lines (skipping bare `"[Episodic Memory]"` header), and inject them into `extra-system` + `:memory` slot telemetry.
3. **`src/bb_agent/self_heal.clj`:**
   - Wire `episodic/consolidate!` into `heal! {:apply? true}` and expose `:episodic-consolidated` in the heal report.
4. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v138_episodic_hygiene_test.clj`:**
   - Expand chaos suite from 43 to **45 probes** (`:episodic-jaccard-consolidation`, `:autonomy-episodic-recall-injection`).
