# ADR 0207 — v2.6.0: Tiered Half-Life Temporal Decay & Stale-Rule Pruning for Learned Taste

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Benchmark Bar:** OpenCrabs + modern temporal preference memory architectures (tiered half-life decay & confidence pruning; Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`bb-agent.taste` reinforces repeated rules asymptotically toward `0.99`, but **never decays unreinforced rules**. A 6-month-old one-off `:distilled` guess (`confidence = 0.65`, `reinforcements = 1`) permanently retains the exact same rank and prompt-budget weight as a preference distilled yesterday, causing long-horizon context pollution inside the 900-char `taste/pack-context` budget.

## 2. Rich Hickey Gap Analysis

| Capability | Static Rules (`AGENTS.md`) | Vector DB (Infinite Recall) | Theseus `v2.5.0` (`taste.clj`) | Theseus `v2.6.0` (`taste_recall.clj` + `taste_loop.clj`) |
|---|---|---|---|---|
| **Immortal core constraints** | Manual | None | `:pinned? true` | `:pinned? true` ($\infty$ half-life, never decays) |
| **Temporal decay** | None | None ("perfect recall" flaw) | None (static `:confidence`) | Pure tiered half-life: `:distilled` = 60d (+30d per reinforcement, cap 365d), `:explicit` = 180d |
| **Budget-aware ranking** | N/A | Cosine only | Static `:confidence` | `effective-confidence` (time-decayed) inside `select-rules` & `rank-eligible` |
| **Deliberate forgetting** | Manual edit | Manual | Manual `forget <id>` only | `bb taste prune [--dry-run]` + `taste_profile` action `"prune"` removes unpinned rules below `0.25` effective confidence |
| **Latency & deps** | 0 ms / 0 deps | Vector index | <1 ms / 0 deps | Pure `Math/pow`, <0.1 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `taste_recall/effective-confidence`** | 1 | 5 | Deterministic, testable with explicit `now-ms`, zero disk mutation on read; pinned rules are immune | Rules missing `:updated/at-ms` gracefully fall back to raw `:confidence` (100% backwards-compatible) |
| **Tiered reinforcement-extended half-life** | 1 | 5 | One-off distilled guesses fade in ~60d while reinforced habits last up to 365d and explicit rules last 180d | Any re-occurrence via `taste/record!` resets `:updated/at-ms` and boosts `:reinforcements`, immediately reviving the rule |
| **`prune-stale!` (`bb taste prune [--dry-run]`)** | 1 | 4 | Deliberate forgetting keeps `state/taste.edn` lean and prevents stale context bloat | Never prunes `:pinned? true` rules; supports `:dry-run? true` preview before deletion |

## 4. False-Positive & Latency Risk Check

- **Pinned safety:** Pinned rules always return raw `:confidence` and are never eligible for pruning.
- **Backwards compatibility:** Existing tests and rules without `:updated/at-ms` (or created just now) have `elapsed = 0` → `effective-confidence == confidence`, so zero regressions on existing scoring/packing tests.
- **Latency:** One `Math/pow` per active rule (`<0.05 ms` for 100 rules).

## 5. Recommendation

Add `half-life-days` and `effective-confidence` to `src/bb_agent/taste_recall.clj`, wire effective-confidence filtering/sorting into `taste/select-rules` & `taste_recall/ranked-matches`, add `taste_loop/prune-stale!` + `bb taste prune [--dry-run]` + `taste_profile` action `"prune"`, add unit tests in `test/bb_agent/taste_loop_test.clj`, and add chaos probe `:taste-temporal-decay-ranks-fresh-and-prunes-stale-while-preserving-pinned` (`241/241`).
