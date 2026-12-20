# ADR 0203 — v2.2.0: Closed-Loop Taste Compliance Telemetry, Poison-Immune Extraction & Human-Session Backfill

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 — Learning Taste Effectively
- **Benchmark Bar:** OpenCrabs + modern coding-agent preference/rubric harnesses (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth (Live Telemetry Audit)

Inspecting live `/Users/moe/theseus/state/` on `v2.1.0` revealed three concrete defects in Theseus's taste learning loop:

1. **Zero live rules after 134 sessions (`state/taste.edn` absent):** Running `taste/extract-taste-signals` over all 22 human `telegram-*.edn` sessions returned **0 hits**, because real operator corrections (`"stop truncating"`, `"i hate truncation"`, `"don't truncate"`) did not match the narrow 3-pattern regex (`prefer X over Y`, `never use X`, `always use X`).
2. **1,654 poison signals in automated sessions:** Running the same extractor over all 134 sessions extracted 1,654 false-positive rules from automated cron/subagent prompts — notably `"Do NOT use any tools"` → `{:avoid-terms ["any"]}` because determiner stopwords (`"any"`, `"all"`, `"some"`, `"no"`, `"your"`, `"my"`) were absent from `taste_recall/stopword-terms` and automated sessions (`rsi-*`, `subagent-*`, `cron-*`, `schedule-*`, `brief-*`, `scout-*`, `goal-*`) were not filtered out.
3. **Open-loop enforcement (`score-output` unwired):** `taste/pack-context` injected learned rules into system prompts, but `taste/score-output` was never called on `(:assistant/final completed)` inside `autonomy_wiring/on-turn-finished!`. Theseus had no empirical compliance ledger measuring whether replies actually obeyed learned taste rules.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Static Rules (`AGENTS.md` / `.cursorrules`) | LLM-as-a-Judge Rubric Gate | Theseus `v2.1.0` (`taste.clj`) | Theseus `v2.2.0` (`taste_loop.clj` + `taste.clj`) |
|---|---|---|---|---|
| **Correction capture** | Manual prose edits only | Offline prompt curation | 3 rigid regexes (`always/never use`, `prefer X over Y`) | Natural-language corrections (`stop <verb>ing`, `i hate X`, `don't/never <verb>`, `always <verb>`) + group-history stripping |
| **Poison immunity** | N/A (manual) | Prompt-dependent | None (`"Do NOT use any tools"` → avoid `"any"`) | Automated-session exclusion + determiner stopword guard + prompt-length cap + slash-command filter |
| **Closed-loop compliance** | None (write-only rules) | Extra LLM call per turn (+1–3s, self-preference bias) | Manual `taste_profile score` only | Deterministic `<1 ms` post-turn `observe-output!` wired into `autonomy_wiring/on-turn-finished!` + per-rule compliance ledger |
| **Cold-start bootstrap** | Static file | Manual seed set | Empty until manual `record` | `bb taste backfill [--dry-run]` over human interactive sessions only |
| **Runtime latency & deps** | 0 ms / 0 deps | +1,000–3,000 ms / extra API cost | <1 ms / 0 deps | <1 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Deterministic poison-immune extractor (`taste_loop.clj`)** | 2 | 5 | Eliminates `"any"` / cron-prompt poisoning; captures real Telegram corrections (`"stop truncating"`) | Regexes won't catch deeply implicit sarcasm; explicit `taste_profile record` remains available for nuanced rules |
| **Post-turn compliance telemetry (`observe-output!`)** | 2 | 5 | Zero-LLM-cost empirical compliance rate (`clean-turns / scored-turns`, per-rule violations) stored inside existing `state/taste.edn` | Soft-gate logging rather than blocking replies — avoids false-positive stalls on legitimate meta-discussion of avoided terms |
| **Human-only `bb taste backfill [--dry-run]`** | 1 | 4 | Bootstraps `taste.edn` from real `telegram-*`/`cli-*` history without touching `rsi-*`/`subagent-*` | Runs offline on demand; idempotent via `taste/record!` deduplication |

## 4. False-Positive & Latency Risk Check

- **False-positive poison risk:** Guarded by 4 independent gates: (a) automated session ID prefix blocklist (`rsi-`, `subagent-`, `cron-`, `schedule-`, `brief-`, `scout-`, `goal-`), (b) expanded determiner/quantifier stopword set in `taste_recall/stopword-terms`, (c) stripping `[Recent group history ... --- end history ---]` wrappers and rejecting slash commands (`/stop`) and long pasted prompts (`> 1200` chars), and (d) requiring non-stopword target terms (`>= 2` chars).
- **Latency risk:** `observe-output!` runs pure compiled regex matching over task-eligible rules in `<1 ms` inside `on-turn-finished!` (after reply generation) and skips disk writes when 0 rules are eligible.

## 5. Recommendation & Implementation Plan

1. Expand `taste_recall/stopword-terms` with determiners/quantifiers so `"any"`, `"all"`, `"some"`, `"no"`, `"your"`, `"my"` can never become `:avoid-terms`.
2. Create cohesive `src/bb_agent/taste_loop.clj` (< 250 LOC) owning:
   - `automated-session?` and `strip-group-history`
   - `extract-natural-signals` (additive natural-language corrections + poison guards)
   - `observe-output!`, `maybe-observe-output!`, and `compliance-report` (atomic `:compliance` telemetry inside `state/taste.edn`)
   - `backfill-from-sessions!` (`bb taste backfill [--dry-run]`)
3. Wire `taste_loop/extract-natural-signals` into `taste/extract-taste-signals`, `taste_loop/compliance-report` & `backfill` into `taste/handle-tool` + `taste/-main`, and `taste_loop/maybe-observe-output!` into `autonomy_wiring/on-turn-finished!`.
4. Add unit tests (`test/bb_agent/taste_loop_test.clj`, registered in `bb.edn`) and deterministic chaos probe `:taste-loop-blocks-poison-and-tracks-live-output-compliance` (`237/237`).
