# ADR 0192 — Deterministic Taste Profile Hygiene Audit (`taste_profile` `action: "audit"`, `v1.191.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Seam:** `src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, `src/bb_agent/tools.clj`

## Context

As an operator's learned Taste Profile (`state/taste-profile.edn`) accumulates rules from explicit recordings (`record`) and automatic turn distillation (`distill-turn!`), three silent quality hazards erode recall precision and context budgets:
1. **Term Contradictions:** One active rule prefers term `T` (`:prefer-terms`) while another active rule (or the same rule) avoids `T` (`:avoid-terms`), injecting conflicting instructions into the same prompt.
2. **Redundant Rules:** Two active rules in the same `:domain` carry identical non-empty `[prefer-terms avoid-terms]` sets, burning `default-pack-budget` twice and displacing distinct rules.
3. **Unreachable Rules:** Active rules whose `:require-terms` and `:exclude-terms` overlap (`:require-exclude-conflict`), or unpinned rules with no `:recall-terms`, no `:prefer-terms`, no `:avoid-terms`, and no topical phrases (`:no-recall-trigger`), can never match any task query.

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + Preference Memory Systems)

### Feature Comparison Matrix

| Capability | OpenCrabs | Vector/NLI Memory Hygienes | Theseus Before (`v1.190.0`) | Theseus After (`v1.191.0`) |
| --- | --- | --- | --- | --- |
| Cross-rule term contradiction detection | None | LLM/NLI judge (non-deterministic, slow) | None (only single-rule `explain`/`compare`) | Deterministic `audit-rules` (`:contradictions`) |
| Redundant same-domain rule detection | None | Embedding cluster pass | None | Exact normalized term-set duplicate check (`:redundant`) |
| Logically unreachable rule detection | None | None | None | `:require-exclude-conflict` + `:no-recall-trigger` (`:unreachable`) |
| Operator & agent surface | N/A | Background cron only | `record`, `revise`, `compare`, `list`, `score`, `pack`, `explain`, `forget` | Adds `taste_profile` `action: "audit"` + `bb taste audit` |
| Dependencies & runtime cost | N/A | Embedding model / LLM calls | Zero extra deps | Zero extra deps, pure O(R²) `< 1ms` |

### Benefits & Tradeoffs

- **Benefits:**
  - Deterministic, reproducible, zero-LLM hygiene check over the live taste store.
  - Surfaces exact conflicting rule IDs and offending terms so the operator or agent can immediately resolve them with `revise` or `forget`.
  - Respects disjoint scopes: two rules whose `:require-terms` / `:exclude-terms` make them mutually exclusive are not falsely flagged as runtime contradictions.
  - Keeps `src/bb_agent/taste.clj` strictly `<= 500 LOC` by placing all pure audit logic in `src/bb_agent/taste_recall.clj`.
- **Tradeoffs:**
  - Detects exact normalized term conflicts (not fuzzy semantic paraphrases like `"concise"` vs. `"verbose"` without explicit `:prefer-terms`/`:avoid-terms`). This is deliberate: zero false positives, zero LLM/embedding dependencies, and fast enough to run inline during turns and CI.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| LLM-as-judge pairwise audit | High (network latency, cost, flaky verdicts) | Medium | Reject |
| Auto-delete conflicting rules silently | Medium (risk of deleting operator's newer intent) | Low (unsafe) | Reject |
| **Pure deterministic `recall/audit-rules` exposed via `taste_profile` `action: "audit"` + `bb taste audit`** | **Low (~55 LOC pure Clojure)** | **High (instant, exact, inspectable hygiene report)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Mutually disjoint scopes (`a` requires a term that `b` excludes, or vice versa) are excluded from cross-rule `:contradictions` so domain-scoped exceptions (`"use X for A, avoid X for B"`) remain clean.
- **Latency:** Pure in-memory set operations over active rules (`< 1ms` for 100+ rules).

## Decision

Add pure `bb-agent.taste-recall/audit-rules` and expose it as `taste_profile` `action: "audit"` (with optional `:domain`) and CLI `bb taste audit`. Advertise `audit` in `src/bb_agent/tools.clj`, add regression coverage in `test/bb_agent/taste_test.clj`, and add a deterministic chaos probe in `src/bb_agent/chaos_probes_ops.clj`.

## Empirical Receipts

- **Baseline (`v1.190.0`):** `taste_profile` `{:action "audit"}` returned `:status :error` (`"Unknown taste_profile action: audit"`).
- **After (`v1.191.0`):** Detects `1/1` cross-rule term contradiction (while passing `1/1` mutually disjoint scoped pair with `0` false positives), `1/1` same-domain redundant pair, and `2/2` unreachable rules (`:require-exclude-conflict` + `:no-recall-trigger`), returning `{:ok? true :issue-count 0}` on a clean profile.
