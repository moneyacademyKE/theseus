# ADR 0106 — `repo_map` Single-File Line-Numbered Symbol Outline & Related-Test Discovery (`v1.90.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.90.0`
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 SWE-bench / SWE-Edit / LSP-first coding-agent harnesses)

---

## 1. Problem & Friction Statement

In `v1.89.0`, `bb-agent.repo-map` already implemented multi-language symbol extraction (`extract-symbols` with exact 1-based `:line` numbers), dependency extraction (`extract-deps`), and test-to-source pairing (`find-related-tests`), **but the live `repo_map` tool handler only supported directory-wide PageRank summaries**:

1. **Passing a single file to `repo_map` returned 0 files / 0 symbols:** Because `collect-repo-files` only walked directories (`(.isDirectory root-file)`), calling `repo_map {:path "src/bb_agent/core.clj"}` silently returned an empty map.
2. **No line-numbered single-file outline:** Agents navigating a 300–500 LOC file had to dump the whole file via `read_file` or run multiple `search` queries just to find where a `defn`/`defn-`/function/class started before issuing a targeted `read_file(start_line, end_line)`.
3. **`find-related-tests` was unwired from the live tool handler:** Agents editing a source file had to guess or `list_files` to find its paired test file(s) even though `repo-map/find-related-tests` already existed.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | SWE-Edit / LSP-First Harnesses (2026) | Theseus `v1.89.0` (Before) | Theseus `v1.90.0` (Target) |
|---|---|---|---|---|
| **Single-file line-numbered symbol outline** | Symbol outline with line ranges | Dedicated `file_outline` / LSP symbols | Empty result on file `:path` | `repo_map` detects regular file `:path` (or `:file`) → instant `<1 ms` line-numbered outline (`L<n> <kind> <name>`) |
| **Private + public symbol visibility** | Full file outline | Full file outline | Only top 8 public names, no line numbers | All public + private symbols with exact 1-based `:line`, `:kind`, `:public?` + `:ns` + `:deps` |
| **Paired test discovery (`:include_tests`)** | Test pairing | Test-runner localization | `find-related-tests` existed but unwired | Optional `:include_tests true` returns `:related-tests` from `find-related-tests` |
| **Tool catalog bloat** | Kept lean | Separate tool | 1 `repo_map` tool | Still 1 `repo_map` tool (zero extra tool schemas!) |
| **Secret & binary file guard parity** | Guarded | Guarded | N/A | Refuses `protected-secret-path?` and `binary-file?` on single-file outline |

### 2.2 Benefits & Tradeoffs

- **Zero tool-catalog bloat:** Extending `repo_map` (already in `safe-auto-tools` and `:review`/`:architect`/`:research` read-only modes) avoids adding another tool definition to every LLM system prompt.
- **Instant single-file path (`<1 ms`):** When `:path` points to a regular file (and `:include_tests` is false), `file-outline` reads only that one file without indexing the repository.
- **Tradeoff:** Regex-based symbol extraction (Clojure, JS/TS, Rust, Go, Python, Shell, Markdown) rather than a full Tree-sitter/LSP server — zero new dependencies (Rule 19) and instant cold start.

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Coding-Agent Utility | Risk / Latency | Verdict |
|---|---|---|---|---|
| `file-outline` + `render-file-outline` in `repo_map.clj` | Low (~36 LOC) | High (targeted `read_file` jumping in 1 turn) | `<1 ms`, refuses secrets/binaries | **Ship** |
| Wire file-path detection + `:file` + `:include_tests` into `handlers-map` & `tools.clj` | Minimal (~22 LOC) | High (surfaces `find-related-tests` + zero tool bloat) | Zero regression risk (dir path unchanged) | **Ship** |

---

## 3. Actionable Recommendation

Implement `file-outline` and wire single-file outline + `:include_tests` into `src/bb_agent/repo_map.clj` and `src/bb_agent/tools.clj` via Red/Green TDD (`test/bb_agent/v190_repo_map_file_outline_test.clj`), expand `bb chaos` from **146 → 148 probes**, and certify `v1.90.0` (`100/100`).
