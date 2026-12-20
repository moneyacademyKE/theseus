# ADR 0212 — v2.11.0: `edit_file` Ambiguous-Match Context Windows (Single-Turn Disambiguation)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness
- **Benchmark Bar:** OpenCrabs + modern coding-agent `str_replace` harnesses (SWE-agent / Zed ambiguous-match disambiguation; Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`edit_file` (`src/bb_agent/tool/file_edit.clj`) already attaches a 5-line numbered `:nearest-context` window when `old_text` has 0 matches, eliminating follow-up `read_file` calls. However, when `old_text` matches **multiple times** (exact or fuzzy), `apply-edit-transform` returned only bare line numbers (`on lines 12, 48, 91`) with **zero surrounding context** — forcing the model to burn extra `read_file` calls just to see which occurrence to target.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Bare `str_replace` | Theseus `v2.10.0` (`file_edit.clj`) | Theseus `v2.11.0` (`file_edit.clj`) |
|---|---|---|---|
| **0-match recovery** | Bare "not found" | 5-line numbered `:nearest-context` | Preserved verbatim |
| **Multi-match exact ambiguity** | Bare "ambiguous" | Line numbers only (`:match-lines`) | Line numbers + bounded 3-line numbered context windows (`:match-contexts`, up to 5 sites) |
| **Multi-match fuzzy ambiguity** | None | Line numbers only (`:match-lines`) | Line numbers + bounded 3-line numbered context windows (`:match-contexts`, up to 5 sites) |
| **Multi-edit batch propagation** | N/A | Propagates `:edit-index` + `:match-lines` | Propagates `:match-contexts` cleanly through `edit-file!` |
| **Latency & deps** | 0 ms / 0 deps | <0.2 ms / 0 deps | <0.2 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `match-contexts` helper in `file_edit.clj`** | 1 | 5 | Eliminates 1–3 follow-up `read_file` round-trips per ambiguous edit; works identically for exact and fuzzy multi-matches | Capped at 5 sites × 3 lines × 120 chars (`<= ~2 KB` max) so repeated boilerplate never bloats context |

## 4. False-Positive & Latency Risk Check

- **Zero happy-path overhead:** Runs only when `old_text` matches `> 1` times and `replace_all` is false.
- **Backwards compatibility:** Preserves exact `"Ambiguous match:"` / `"Ambiguous fuzzy match:"` prefix and `:match-lines` vector.

## 5. Recommendation

Add `match-contexts` to `src/bb_agent/tool/file_edit.clj`, wire `:match-contexts` into both exact and fuzzy ambiguous-match branches and `edit-file!` error propagation, add unit tests in `test/bb_agent/v1117_edit_search_diagnostics_test.clj`, and add deterministic chaos probe `:edit-file-ambiguous-match-returns-numbered-context-windows` (`246/246`).
