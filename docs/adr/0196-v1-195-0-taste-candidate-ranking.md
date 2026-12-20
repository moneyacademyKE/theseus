# ADR 0196 — Deterministic Best-of-N Candidate Ranking & Bad-Exemplar Drift Check (`taste_profile` `action: "rank"`, `v1.195.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Seam:** `src/bb_agent/taste_recall.clj`, `src/bb_agent/taste.clj`, `src/bb_agent/tools.clj`

## Context

`taste_profile` `action: "score"` grades one candidate output at a time against `:avoid-terms` and `:prefer-terms`. Two practical gaps remained when agents or operators compare draft outputs against learned taste:
1. **No deterministic Best-of-N ranking:** Comparing 2–8 candidate drafts required repeated `score` calls and manual tie-breaking — and two violation-free drafts both scored `100/100` even when one actively matched learned `:prefer-terms` and the other did not.
2. **Stored `:bad` exemplars were invisible to scoring:** A rule with `:bad-example "- Shipped"` and `:avoid-terms ["bullets"]` gave a draft containing verbatim `"- Shipped"` a clean `100/100` because it never checked stored negative exemplars.

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs + Best-of-N Rubric Alignment)

### Feature Comparison Matrix

| Capability | OpenCrabs | LLM-as-a-Judge Best-of-N | Theseus Before (`v1.194.0`) | Theseus After (`v1.195.0`) |
| --- | --- | --- | --- | --- |
| Multi-candidate ranking (2–8 drafts) | None | Non-deterministic LLM judge (high latency/cost) | Single-draft `score` only | Deterministic `taste_profile` `action: "rank"` (`recall/rank-outputs`) |
| Positive preference tie-breaking | None | Prompt-dependent | Both clean drafts tie at `100` | Ranks by `:effective-score` desc, then `:matched-prefers-count` desc |
| Verbatim `:bad` exemplar drift check | None | Prompt-dependent | Ignored in scoring | Flags verbatim `:examples :bad` snippets (`>= 6` chars, case-insensitive) |
| Task-scoped rubric (`:query` / `:domain`) | N/A | Manual prompt assembly | Supported on `score` | Reuses exact `rank-eligible` + `score-output` pipeline |
| Dependencies & runtime cost | N/A | Extra LLM call per comparison | Zero extra deps | Zero extra deps, pure `< 1ms` |

### Benefits & Tradeoffs

- **Benefits:**
  - Gives agents a zero-latency, deterministic Best-of-N selector (`:winner-index`, `:tie?`, `:ranking`) before delivering high-stakes prose, UI copy, or code summaries.
  - Activates stored contrastive `:examples :bad` snippets as measurable drift detectors without breaking existing `score-output` `:score`/`:passed?` contracts.
  - Keeps `src/bb_agent/taste.clj` strictly `<= 500 LOC` by placing pure ranking & exemplar-matching logic in `src/bb_agent/taste_recall.clj`.
- **Tradeoffs:**
  - Bad-exemplar matching requires `>= 6` trimmed characters and exact case-insensitive substring match to avoid noisy false positives on short tokens.

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| Secondary LLM-as-a-Judge ranker | High (latency, token spend, non-determinism) | Medium | Reject |
| **Pure deterministic `recall/rank-outputs` + verbatim bad-exemplar check wired into `taste_profile` `action: "rank"`** | **Low (~45 LOC pure Clojure)** | **High (instant Best-of-N taste selection + negative exemplar enforcement)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Blank/short (`< 6` chars) `:bad` exemplars are ignored; when `:query` matches zero rules, returns `:winner-index nil :checked-rules 0` instead of hallucinating a winner.
- **Latency:** Pure in-memory string matching (`< 1ms` for 8 candidates × 50 rules).

## Decision

Add `recall/rank-candidates?` and `recall/rank-outputs` in `src/bb_agent/taste_recall.clj`, expose `taste_profile` `action: "rank"` in `src/bb_agent/taste.clj` (staying `<= 500 LOC`), advertise `rank` + `candidates` in `src/bb_agent/tools.clj`, and pin with unit tests + deterministic chaos probe.

## Empirical Receipts

- **Baseline (`v1.194.0`):** `taste_profile` `{:action "rank" ...}` returned `:status :error` (`"Unknown taste_profile action: rank"`).
- **After (`v1.195.0`):** Across 3 drafts (one with verbatim `:bad` exemplar `"- Shipped"`, one clean neutral draft, one clean draft matching `:prefer-terms ["table"]`), `rank` selects candidate `3` (`:winner-index 3`, `:tie? false`, `:effective-score 100`, `:matched-prefers-count 1`) over neutral candidate `2` (`100`, `0` prefers) and penalizes bad-exemplar candidate `1` (`:effective-score 85`, `:bad-exemplar-count 1`).
