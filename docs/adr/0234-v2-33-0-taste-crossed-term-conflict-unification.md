# ADR 0234 — Crossed-Term & Scope-Aware Taste Conflict Unification (`v2.33.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 2 — Learning Taste Effectively (Class-of-Defect Repair, AGENTS.md Rule 22)
- **Benchmark Bar:** OpenCrabs + Modern Preference-Learning Conflict Resolution

## 1. Defect Shape & Rich Hickey Gap Analysis

In `v2.32.0`, `bb-agent.taste` (`opposite-primary-conflict?`, used by both `record!` and `revise-rule`) and `bb-agent.taste-recall` (`pair-contradictions`, used by `audit`) used **two incompatible definitions of rule conflict**:

| Scenario | `taste/opposite-primary-conflict?` (`v2.32.0`) | `taste-recall/pair-contradictions` (`audit`) | Unified `taste-recall/rules-conflict?` (`v2.33.0`) |
|---|---|---|---|
| `"prefer babashka over python"` + `"never use python"` (both avoid `python`) | **FALSE POSITIVE** — kills `"prefer babashka over python"` | No conflict (agreement) | **No conflict (agreement preserved)** |
| `"prefer babashka over python"` + `"prefer python over bash"` (crossed `python`, same `:prefer` polarity) | **FALSE NEGATIVE** — leaves both active | Flags `:term-conflict` on `python` | **Supersedes older rule cleanly** |
| `"always use X"` (`:require-terms ["ui"]`) + `"never use X"` (`:exclude-terms ["ui"]`) (disjoint scopes) | **FALSE POSITIVE** — clobbers disjoint-scope rule | No conflict (`scopes-disjoint?`) | **No conflict (both scoped rules coexist)** |
| Revising a rule to prefer & avoid the same term | Allowed (then flagged by `audit`) | Flags `:self-contradiction` | **Rejected cleanly at `revise!`** |

### Complexity vs. Utility Matrix
- **Utility:** `9 / 10` — fixes 3 live preference-learning bugs (agreeing rule destruction, same-polarity reversal leakage, disjoint-scope clobbering) in one stroke.
- **Complexity:** `1 / 10` — deletes duplicate broken logic in `taste.clj` and promotes the existing pure `pair-contradictions` + `scopes-disjoint?` seam in `taste_recall.clj` (`-3` net LOC, zero new deps).

## 2. Decision

1. Promote `rules-conflict?` in `src/bb_agent/taste_recall.clj` using `pair-contradictions` (crossed `prefer ∩ avoid` terms + `scopes-disjoint?`).
2. Replace `opposite-primary-conflict?` in `src/bb_agent/taste.clj` with `recall/rules-conflict?` across BOTH `record!` and `revise-rule` (excluding `(= (:id %) id)` in `revise-rule` and rejecting self-contradictory `prefer ∩ avoid` revisions).
3. Add absence-gated regression tests in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-crossed-term-conflict-unifies-record-revise-and-audit` (`268/268`).
