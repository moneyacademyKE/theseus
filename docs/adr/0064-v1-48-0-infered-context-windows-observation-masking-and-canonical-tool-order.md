# ADR 0064 — 2026 Model Context Windows (`infered/*`), Target-Preserving Observation Masking & Canonical Tool Schema Order (`v1.48.0`)

- **Status:** Accepted
- **Date:** 2026-12-05
- **Release:** `v1.48.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`), grounded in 2026 long-horizon agent research (OpenHands, SWE-agent, Claude Code, *The Complexity Trap* observation masking, and KV prefix-cache stability patterns).

---

## 1. Context & Empirical Codebase Findings

Inspecting `src/bb_agent/compression.clj` and `src/bb_agent/tools.clj` in full exposed three quiet bottlenecks hurting long-horizon reasoning and KV prefix-cache hit rates:

1. **Infered Router & 2026 Frontier Models Clamped to 32k Context Window (`compression.clj:30-51`):**
   - `model-token-prefixes` had no entries for `infered/`, `gpt-6`, `gemini-4`, `grok-4`, `glm-5`, `kimi-k`, `minimax-m`, or `muse-spark`.
   - Consequently, every `infered/auto` turn fell back to `default-model-tokens` (`32000`), yielding `base = 32,000 chars` minus ~24,000 system/brain overhead = **`8,000 chars` (`min-history-chars`)** — aggressively pruning live tool outputs after ~2k tokens even though the serving models have 128k–1M context windows.
2. **Observation Masking Dropped File/Command Target Provenance (`compression.clj:117-132`):**
   - `summarize-tool-entry` rendered `read_file ok (4200 chars): <preview>` without recording `:path`, `:cmd`, `:query`, or `:url`. On 180-file workspaces (like ShellBench), once old tool outputs were masked, the model lost track of *which* file or command produced a breadcrumb and had to re-read files unnecessarily.
3. **Non-Canonical Tool Schema Ordering (`tools.clj:324-341`):**
   - `active-definitions` emitted tools in declaration order (and appended `discover_tools` at the tail), without canonical lexicographical sorting by `:function :name`. Modern prompt-cache-aware harnesses sort tool declarations deterministically so dynamic discovery/enabling never shuffles schema bytes unnecessarily.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | 2026 Harnesses (OpenHands / SWE-agent / Claude Code) | Theseus `v1.47.0` | Theseus `v1.48.0` |
|---|---|---|---|---|
| 2026 & router model context windows | Provider-calibrated | 128k–1M token window scaling | `infered/*`, `gpt-6`, `grok-4`, `glm-5`, `gemini-4` fall back to **32k** (clamping history to 8k chars!) | **Recognizes `infered/` (`128k`), `gpt-6`/`gemini-4`/`grok-4` (`256k`), `glm-5`/`kimi-k`/`minimax-m`/`muse-spark` (`128k`)** |
| Observation masking provenance | Structured tool summaries | Observation masking preserving target/action (*Complexity Trap*) | `summarize-tool-entry` drops `:path`, `:cmd`, `:query`, `:url` | **Embeds `[path=...]`, `[cmd=...]`, `[query=...]`, `[url=...]` in masked breadcrumbs** |
| Tool schema byte stability | Deterministic | Canonical lexicographical sorting by tool name | Arbitrary declaration order | **`active-definitions` canonically sorted by `:function :name`** |

### 2.2 Benefits, Tradeoffs & Complexity vs. Utility

| Change | Complexity | Runtime Overhead | Long-Horizon Utility | Verdict |
|---|---|---|---|---|
| Add `infered/` & 2026 models to `model-token-prefixes` | Trivial (~8 lines) | 0ms | **Very High** (unlocks 96k-char working memory on `infered/auto` instead of 8k!) | **Ship now** |
| Target-preserving observation masking (`:path`/`:cmd`/`:query`/`:url`) | Very Low (~10 lines) | 0ms | **High** (prevents redundant re-reads after pruning) | **Ship now** |
| Canonical `sort-by` `:function :name` in `tools/active-definitions` | Trivial (~3 lines) | 0ms | **High** (deterministic KV prefix-cache schema order) | **Ship now** |

---

## 3. Decision & Implementation Plan

1. **`src/bb_agent/compression.clj`:**
   - Extend `model-token-prefixes` with `"gemini-4"`, `"gpt-6"`, `"grok-4"` (`256000`), and `"infered/"`, `"glm-5"`, `"kimi-k"`, `"minimax-m"`, `"muse-spark"` (`128000`).
   - Enrich `summarize-tool-entry` with `[path=...]`, `[cmd=...]`, `[query=...]`, or `[url=...]` (truncated to 80 chars) when present on the tool result map.
2. **`src/bb_agent/tools.clj`:**
   - Sort `active-definitions` canonically by `(get-in d [:function :name])`.
3. **Red/Green TDD & Chaos (`test/bb_agent/v148_context_cache_test.clj`, `src/bb_agent/chaos_probes_ops.clj`):**
   - Confirm RED tests before implementation, confirm GREEN, expand deterministic chaos suite from 62 to **64 probes**, and certify `100/100 Grade A+`.
