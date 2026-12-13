# ADR 0126 — Edit Indentation-Preserving Fuzzy Re-Indent, Multi-Line Miss Context & Search Zero-Match Recovery Hints (`v1.115.0`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal
- **Benchmark Bar:** OpenCrabs (plus Aider & OpenCode for edit/search ergonomics; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

---

## 1. Empirical Friction Baseline (Live RSI Digest)

From live `/Users/moe/theseus/state/rsi/digest.md` (`2,134` turns):
- `edit_file`: `371 ok / 21 fail / 20 denied` (`5.3%` failure rate)
- `search`: `394 ok / 37 fail` (`8.6%` failure rate)

Direct code inspection of `src/bb_agent/tool/file.clj` uncovered three concrete friction defects on these exact two tools:
1. **Fuzzy-line edit indentation corruption (`file.clj:539-547`):** When `old_text` fails exact match and falls back to `fuzzy-line-matches` (trimmed lines match, indentation differs), `edit_file` spliced `new_text` verbatim without applying the indentation delta between the matched file block and `old_text` — silently corrupting indentation in Python, YAML, Markdown, and Clojure.
2. **Single-line `edit_file` miss diagnostic (`file.clj:430-452, 525-529`):** When `old_text` is not found, `nearest-line-hint` returned only 1 line (`Closest match near line N: ...`), forcing the model to burn a full extra `read_file` round-trip to inspect surrounding lines before retrying.
3. **Silent zero-match case-sensitivity trap in `search` (`file.clj:968-998`):** A case-sensitive search returning `0` matches gave no signal when case-insensitive matches existed in the target tree, leading models to falsely conclude a symbol doesn't exist.

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison vs OpenCrabs, Aider & OpenCode

| Capability | OpenCrabs (Bar) | Aider | OpenCode | Theseus (Before `v1.115.0`) | Theseus (`v1.115.0` Target) |
|---|---|---|---|---|---|
| **Fuzzy-line edit indentation preservation** | Self-healing edit retry | Indentation-adjusted search/replace | Fuzzy block matcher preserving leading whitespace | Splices `new_text` verbatim (corrupts indent on fuzzy match) | Pure `reindent-replacement` preserves file block indentation delta on fuzzy matches |
| **`edit_file` miss context window** | Actionable error snippet | Shows mismatching block | Returns surrounding context | 1-line hint (`Closest match near line N`) | 5-line numbered context window (`L(N-2)..L(N+2)`) in error message + `:nearest-context` |
| **`search` zero-match recovery** | Self-healing fallback | Repo-map symbol fallback | Case-insensitive / ripgrep hints | Empty `:matches []` with no recovery hint | Zero-overhead-on-hit probe: on 0 exact matches, flags up to 3 case-insensitive hit paths with `:hint` |
| **Pre-write syntax validation** | Compiler/LSP feedback | Tree-sitter / linter | LSP diagnostics | Built-in Clojure/JSON/EDN `syntax-check-content` | Preserved intact (zero regression) |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| **Fuzzy-line indentation preservation (`reindent-replacement`)** | Prevents indentation corruption in Python/YAML/Clojure when LLM indent drifts by 2–4 spaces; keeps relative inner indent intact | Could mis-indent if `old_text` and file mix tabs and spaces | Compute exact leading whitespace delta from first non-blank line; when file indent is longer, prepend missing prefix; when shorter, strip only matching leading whitespace prefix; leave blank lines blank |
| **5-line numbered miss context (`nearest-line-hint`)** | Saves 1 full LLM + `read_file` turn on every `edit_file` miss | Adds ~250 chars to error payload only on failed edits | Bounded to 5 lines (`line-2..line+2`), clipped to 120 chars/line; zero cost on successful edits |
| **Zero-match case-insensitive hint in `search`** | Prevents false "doesn't exist" conclusions without changing search semantics | Scans files a second time ONLY when 0 matches were found and `case_insensitive` is false and `regex` is false | Short-circuits after finding 3 sample files (uses already-cached `search-text-cache` in memory); zero cost when >= 1 match is found |

### Complexity vs Utility Matrix

| Candidate | Implementation Complexity | Utility / Friction Reduction | False-Positive / Latency Risk | Verdict |
|---|---|---|---|---|
| `reindent-replacement` on fuzzy `edit_file` | Low (~25 LOC pure fn) | **High** (eliminates silent indent corruption on fuzzy edits) | Zero on exact matches; preserves inner indent on fuzzy matches | **SHIP** |
| 5-line numbered `:nearest-context` on `edit_file` miss | Low (~15 LOC pure fn) | **High** (eliminates extra `read_file` turn on edit miss) | Zero on successful edits | **SHIP** |
| Zero-match case-insensitive `:hint` in `search` | Low (~20 LOC, reuses `search-text-cache`) | **High** (prevents false absence claims in case-sensitive searches) | Zero on non-empty searches; short-circuits at 3 files | **SHIP** |
| External LSP daemon per language | Very High (external binaries, lifecycle, memory) | Medium (Babashka already has in-process Clojure/JSON/EDN `syntax-check-content` + nREPL) | High operational complexity | **REJECT** |

---

## 3. Actionable Recommendation

Ship all three pure, zero-dependency Pillar B ergonomics upgrades in `src/bb_agent/tool/file.clj` for `v1.115.0`, pinned with Red/Green TDD (`test/bb_agent/v1115_edit_search_ergonomics_test.clj`) and 2 deterministic `bb chaos` probes (`186 → 188` probes).
