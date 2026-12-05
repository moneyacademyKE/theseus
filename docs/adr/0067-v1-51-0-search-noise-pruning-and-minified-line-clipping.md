# ADR 0067 — `search` Build/Vendor Directory Pruning, Minified-Line Clipping & Explicit Truncation Signal (`v1.51.0`)

- **Status:** Accepted
- **Date:** 2026-12-05
- **Target Release:** `v1.51.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, OpenCode, Cline, Codex CLI)

## 1. Context & Problem Statement

Auditing `bb-agent.tool.file/search!` against 2026 coding agent harness search failures (OpenCode ripgrep long-line buffer crashes, Cline `.gitignore`/vendor walker bloat, and silent result capping) exposed three concrete reliability & context-budget flaws in Theseus's `search` tool:

1. **Build/Vendor Directory Bloat (`tool/file.clj:460–468`):**
   `searchable-file?` only excluded `".git"`. Running `search` at a workspace root recursively walked `node_modules/`, `target/`, `dist/`, `build/`, `.next/`, `.venv/`, `__pycache__/`, `.clj-kondo/`, `.cpcache/`, `.lsp/`, `.cache/`, and `coverage/`, wasting I/O and filling `max-search-results` with vendored/generated noise before reaching real source files.
2. **Unbounded Minified / Giant-Line Payload Injection (`tool/file.clj:436–439`):**
   `grep-line` returned `:line/text line` verbatim with no length ceiling. A single match inside a minified `.js`, `.css`, `.svg`, or `.json` file (50–200 KB on one line) injected the entire line directly into `:matches` — bypassing `autonomy_wiring/post-tool-pipeline`'s ACI compression (which operates on `:stdout`/`:stderr`/`:output` strings, not `:matches` vectors) and poisoning the turn's context window.
3. **Silent Match Truncation (`tool/file.clj:524–534`):**
   `search!` silently capped matches via `(take cap ...)` without signaling `:truncated? true`, leaving the agent unable to distinguish "there are only 50 matches in the repo" from "results were cut off at the cap — narrow your `glob` or `path`."

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | OpenCode / Cline / Claude Code (2026) | Theseus `v1.50.0` | Theseus `v1.51.0` (Target) |
|---|---|---|---|---|
| **Skip `.git` internal files** | Yes | Yes | Yes | Yes |
| **Skip build/vendor dirs (`node_modules`, `target`, `dist`, `.venv`, `.clj-kondo`, `.cpcache`, etc.)** | Yes (ignore-aware) | Yes (`rg` default / `.ignore`) | **No — walks everything except `.git`** | **Yes — prunes noisy dirs in relative path beneath `base` while still allowing explicit `path="dist"`** |
| **Minified / long-line clipping** | Bounded output | `--max-columns` / preview truncation | **No — raw 150 KB single lines enter `:matches`** | **Yes — `clip-search-line` (500-char match-centered window + `:line/truncated? true`)** |
| **Explicit `:truncated?` signal on match cap** | Reports truncation | Reports match cap | **No — silent `(take cap)`** | **Yes — takes `(inc cap)` and emits `:truncated? true` when more matches exist** |
| **Zero-dependency pure Babashka path** | Rust `ignore` crate | External `rg` binary | Pure Babashka (`babashka.fs`) | Pure Babashka (zero new deps, zero external binary drift) |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Relative-Path Build/Vendor Directory Pruning (`ignored-search-dir?`):**
   - *How it works:* Define `default-ignored-search-dirs` (`#{"node_modules" "target" "dist" "build" ".next" ".nuxt" ".venv" "venv" "__pycache__" ".clj-kondo" ".cpcache" ".lsp" ".cache" ".gradle" ".terraform" "coverage"}`). When walking a directory `base`, compute the path relative to `base` and exclude any file whose relative parent components contain an ignored dir name (while always excluding `".git"` anywhere).
   - *Benefits:* Eliminates vendor/build noise and speeds up workspace searches dramatically, while still letting an agent explicitly inspect `path="dist"` or `path="node_modules/some-pkg"` when it deliberately targets that directory.
   - *Trade-offs:* An agent searching repo root for something inside `dist/` won't see it unless it passes `path="dist"` — the exact standard behavior of `ripgrep` / `.gitignore`.
2. **Match-Centered Line Clipping (`clip-search-line`):**
   - *How it works:* If `(count line) <= max-search-line-chars` (`500`), return `line` untouched. Otherwise, locate the match offset (via `str/index-of` for literal queries or `re-find`/matcher position for regex), slice a `500`-char window centered around the hit, and append `" ... [truncated N chars]"` while marking `:line/truncated? true`.
   - *Benefits:* Hard-caps per-match token footprint so minified assets can never blow up context windows, while preserving the exact context around the match instead of blindly taking characters `0..500`.
   - *Trade-offs:* Minor string slicing work only on lines `> 500` chars (zero overhead on normal source code).
3. **Explicit `:truncated?` Cap Indicator:**
   - *How it works:* Take `(inc cap)` matches lazily; if `(> (count raw) cap)`, return `(vec (take cap raw))` and `assoc :truncated? true`.
   - *Benefits:* Eliminates silent completeness illusions (AGENTS/harness guardrail integrity) and prompts the agent to narrow `glob` or `path`.
   - *Trade-offs:* Evaluates at most 1 extra match when at the cap.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **Relative-path build/vendor dir pruning** | **9/10** (stops `node_modules`/`target` flooding every workspace search) | **10/10** (~15 LOC in `tool/file.clj`) | **1/10** (pure data set + `fs/relativize`) | Zero — explicit `path="dist"` still works | **SHIP NOW** |
| **Match-centered minified-line clipping (500 chars)** | **9/10** (closes context-bomb hole bypassing ACI) | **10/10** (~20 LOC pure fn) | **2/10** (self-contained) | Zero — untouched on normal lines `<= 500` chars | **SHIP NOW** |
| **Explicit `:truncated? true` match cap signal** | **8/10** (eliminates silent result loss) | **10/10** (~5 LOC) | **1/10** | Zero | **SHIP NOW** |
| **Shelling out to external `rg --json`** | 6/10 | 4/10 | 7/10 | High — platform dependency, JSON buffer bugs, bypasses `path/checked-read-path` secret guard | **REJECT** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v151_search_hygiene_test.clj` (isolated temp workspace, registered in `bb.edn`) verifying:
   - Root `search` skips `node_modules/`, `target/`, `dist/`, `.venv/`, `.clj-kondo/`, and finds real `src/` matches, while explicit `search` with `path="<ws>/dist"` still searches inside `dist/`.
   - Searching a file with a 10,000-char minified line clips `:line/text` around the match (`<= 560` chars), includes the matched token, and sets `:line/truncated? true`.
   - Exceeding `common/max-search-results` sets `:truncated? true` on the result map, while results `<= cap` omit `:truncated?`.
2. **Implementation (`src/bb_agent/tool/file.clj`):** Add `default-ignored-search-dirs`, `ignored-relative-dir?`, `max-search-line-chars` (`500`), `clip-search-line`, and `:truncated?` cap reporting in `search!`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (68 → **70 probes**):
   - `:search-prunes-vendor-dirs-and-clips-minified-lines`
   - `:search-signals-truncated-when-match-cap-exceeded`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
