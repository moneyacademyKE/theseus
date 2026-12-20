# ADR 0211 — v2.10.0: Automatic Negative Exemplar Capture & Inspectable Markdown Taste Profile Sync

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Benchmark Bar:** OpenCrabs + contrastive inspectable Markdown preference profiles (MAPLE / contrastive exemplars; Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`taste_recall/pack-context` and `taste_recall/rank-outputs` already support contrastive `:good`/`:bad` exemplars (with a `-15` ranking penalty on verbatim `:bad` exemplar repeats), yet `:examples :bad` remained empty unless manually typed into `taste_profile record`. Furthermore, `state/taste.edn` had no human-readable Markdown export (`brain/knowledge/learned-taste-profile.md`) matching `crystallizer/sync-knowledge!`.

## 2. Rich Hickey Gap Analysis

| Capability | Static `AGENTS.md` | LLM Reflection Profile Rewrite | Theseus `v2.9.0` (`taste_loop.clj`) | Theseus `v2.10.0` (`taste_loop.clj` + `taste.clj`) |
|---|---|---|---|---|
| **Negative exemplar capture** | Manual | Extra LLM call per turn | Manual `:bad_example` only | Automatic secret-redacted offending-sentence capture inside `observe-output!` (capped at 3/rule) |
| **Inspectable Markdown profile** | Manual prose | Unstructured prose | Raw `state/taste.edn` only | `bb taste sync` / `taste_profile` `"sync"` → `brain/knowledge/learned-taste-profile.md` grouped by domain + compliance summary |
| **Contrastive ranking feedback** | None | Prompt-only | Penalty existed but `:bad` was empty | Live slips auto-populate `:bad` exemplars that `rank-outputs` & `pack-context` immediately use |
| **Latency & deps** | 0 ms / 0 deps | +1–3s / API cost | <1 ms / 0 deps | <1 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Auto-capture `:bad` exemplar snippet on live violation** | 1 | 5 | Closes the contrastive feedback loop automatically with zero LLM cost; secret-redacted via `session/redact-secrets` and bounded to 3 exemplars / 140 chars | Skips snippets `< 6` chars or blank; dedupes verbatim repeats |
| **`bb taste sync` → `brain/knowledge/learned-taste-profile.md`** | 1 | 4 | Makes learned taste + compliance + contrastive exemplars human-auditable and discoverable by `brain/knowledge` search | Derived read-only view from canonical `state/taste.edn` (single source of truth preserved) |

## 4. False-Positive & Latency Risk Check

- **Secret safety:** Every captured snippet passes through `session/redact-secrets` before persisting to `state/taste.edn` or exporting to Markdown.
- **Zero extra disk lock:** `:bad` exemplar capture rides inside the existing atomic `persist-compliance!` lock in `observe-output!`.

## 5. Recommendation

Add `extract-violation-snippet`, automatic `:bad` exemplar capture in `persist-compliance!`, and `sync-knowledge!` (`bb taste sync`, `taste_profile` `"sync"`) to `src/bb_agent/taste_loop.clj`, wire into `taste.clj` & `tools.clj`, add unit tests in `test/bb_agent/taste_loop_test.clj`, and add chaos probe `:taste-loop-captures-bad-exemplars-and-syncs-markdown-profile` (`245/245`).
