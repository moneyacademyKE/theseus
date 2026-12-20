# ADR 0215 — v2.14.0: Automatic Contrastive `:good` Exemplar Capture & Exemplar Coverage Telemetry

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Benchmark Bar:** OpenCrabs + contrastive calibration-sample rubrics in modern preference-learning agents (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

In `v2.10.0` (ADR 0211), `taste_loop/observe-output!` began automatically capturing secret-redacted `:bad` exemplars whenever a live reply violated a rule's `:avoid-terms`. However, `taste_recall/score-output` **already returns `:matched-prefers`** (`[{:rule-id ..., :term ...}]`), and `taste_recall/pack-exemplars` + `taste_recall/rank-outputs` already reward `:examples :good` (`Preferred example` injection and verbatim ranking bonus) — yet **zero code automatically captured `:good` exemplars** on clean turns. Every learned rule remained one-sided (`Avoid:` only, never paired with `Good:`).

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs | Contrastive Rubric Harnesses | Theseus `v2.13.0` | Theseus `v2.14.0` (Symmetric Contrastive Capture) |
|---|---|---|---|---|
| **Negative (`:bad`) exemplars** | Manual | Curated offline | Auto-captured on `:violations` | Auto-captured on `:violations` (unchanged) |
| **Positive (`:good`) exemplars** | Manual | Curated offline | Manual only (`:good []`) | Auto-captured on clean `:matched-prefers` turns (secret-redacted, 6..140 chars, max 3/rule) |
| **Contrastive calibration pairs** | None | Paired pass/fail samples | One-sided (avoid-only) | Automatic `Good` + `Avoid` pairs fed into `pack-context` & `rank-outputs` |
| **Exemplar coverage telemetry** | None | Dashboard metric | Not measured | `:exemplar-coverage {:rules-with-good :rules-with-bad :contrastive-pairs}` in `compliance-report` |
| **LLM cost / latency** | N/A | Extra judge LLM call | `< 1 ms` | `< 0.1 ms` (reuses `:matched-prefers` already computed by `score-output`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Capture `:good` exemplars only on `:passed? true` turns** | 1 | 5 | Zero extra LLM calls; prevents a reply that violated another rule on the same turn from being saved as a positive calibration sample | Only captures `:good` when `:prefer-terms` is non-empty; pure `:avoid`-only rules still cleanly track `:bad` exemplars |
| **Track `:matched` + `:exemplar-coverage` in `compliance-report`** | 1 | 4 | Makes calibration coverage empirically measurable in `bb taste compliance` and `learned-taste-profile.md` | Pure map reduction over existing `:rules` map (microseconds) |

## 4. False-Positive & Latency Risk Check

- **Secret & PII Safety:** Reuses `extract-violation-snippet` (`session/redact-secrets` + whitespace normalization + `6..140` char clipping) so secrets never enter `[:examples :good]`.
- **Contamination Guard:** Never attaches `:good` exemplars when `(:passed? score-res)` is false or when the rule appears in `:violations`.

## 5. Recommendation

1. Add `attach-good-exemplars` in `src/bb_agent/taste_loop.clj` and wire it into `persist-compliance!` when `(:passed? score-res)` is true and `(seq (:matched-prefers score-res))` is non-empty.
2. Track `:matched` in `update-compliance-map` and expose `:exemplar-coverage` in `compliance-report` + `format-compliance`.
3. Add unit test in `test/bb_agent/taste_loop_test.clj` and deterministic chaos probe `:taste-loop-captures-contrastive-good-and-bad-exemplars` (`249/249`).
