# ADR 0094 — Native Read-Only `list_files` Tool (Depth/Glob/Ignore-Pruned) & `search` `:files_only` Mode (`v1.78.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal (following Pillar A in `v1.77.0`)
- **Benchmark Bar:** OpenCrabs + Claude Code / OpenCode / Codex file-discovery ergonomics (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

Inspecting Theseus's tool registry revealed an actual wiring gap in core file discovery:

1. **`list_files` was referenced in `doom_loop.clj` and `tool.clj` (`cwd` resolution) but never implemented or advertised:**
   - Whenever an agent needs to inspect a directory tree or find files matching a glob (`*.clj`, `src/**/*.js`), it has to shell out (`ls`, `find`) — triggering shell approval checks, shell lexer parsing, and OS subprocess forks — and **cannot** list files at all in read-only modes (`:architect`, `:review`, `:research`, `:ask`) where `shell` is fenced off!
2. **`search` has no `:files_only` mode:**
   - When an agent asks "which files reference symbol `foo`?", `search` returns up to 50 full matching lines (often all from 1–2 dense files), wasting context tokens and hiding matches in other files behind the match cap.

### Feature Comparison Table

| Capability | Theseus (`v1.77.0`) | OpenCrabs / Claude Code / OpenCode | Gap & Real-World Impact |
|---|---|---|---|
| **Native read-only `list_files` (with `:max_depth`, `:glob`, `:max_results`)** | Missing — only referenced in `doom_loop.clj` & `tool.clj` | First-class `Glob` / `list_files` tool, auto-approved, available in read-only modes | **High:** unlocks zero-fork file discovery in all modes (`:architect`, `:review`, `:research`, `:ask`, `:code`) |
| **Default `.git` / vendor subtree pruning + secret filtering** | Only in `search` | Built into `list_files` / `Glob` | **High:** prevents `node_modules` / `.git/objects` context explosions and hides secret files |
| **Bounded depth & truncation signaling (`:truncated?`, `:total-seen`)** | Absent | Bounded defaults + explicit truncation flag | **High:** prevents giant monorepo dumps while telling the agent to narrow `:path`/`:glob` |
| **`search` `:files_only` mode** | Absent — always returns line matches | Supported (`files_with_matches` / `files_only`) | **Medium-High:** compact file-level discovery without hitting the 50-line cap in a single file |

### Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **Native `list_files` (`bb-agent.tool.file`, `tools.clj`, `common.clj`, `modes.clj`)** | Zero subprocess forks (~`2–5 ms` vs `25 ms+` for `find`), works in read-only modes, auto-approved (`safe-auto-tools`), prunes `.git` & vendor dirs at `:pre-visit-dir`, filters out `protected-secret-path?`, deterministic sorted relative paths | Default `:max_depth` = `3` (clamped `1..20`), `:max_results` = `100` (clamped `1..500`); returns `:truncated? true` + `:total-seen` when capped so the agent knows to refine `:path` or `:glob`. |
| **`search` `:files_only true`** | Returns deduplicated matching `:files` vector (capped at `max-search-results`), stopping per-file scan on the **first** matching line | Default `false` leaves existing `:matches` output 100% unchanged. |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Coding-Agent Utility | Latency / Risk | Decision |
|---|---|---|---|---|
| Native `list_files` tool + `safe-auto-tools` + read-only `modes` + aliases (`find_files`, `glob`, `listFiles`) | Low (~55 LOC reusing `fs/walk-file-tree`, `compile-glob-matchers`, `default-ignored-search-dirs`) | **Very High** | **Zero** (sub-5ms, read-only, secret-filtered) | **Ship in `v1.78.0`** |
| `search` `:files_only` flag | Trivial (~15 LOC) | **High** (compact multi-file discovery, early exit per file) | **Faster** than full-line search | **Ship in `v1.78.0`** |

---

## 2. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v178_list_files_and_search_files_only_test.clj`):**
  1. `list_files` lists sorted relative paths, prunes `.git` and `node_modules`, honors `:max_depth`, `:glob`, and `:max_results` with `:truncated?` + `:total-seen`, and omits `protected-secret-path?` files.
  2. `list_files` is auto-approved (`safe-auto-tools`), allowed in read-only modes (`:architect`, `:review`, `:research`, `:ask`), advertised in `tools/definitions`, and healed from common aliases (`find_files`, `glob`, `listFiles`).
  3. `search` with `:files_only true` returns distinct matching file paths (`:files`), works with `:regex`, `:case_insensitive`, and `:glob`, and respects the result cap.
- **Chaos probes (`bb-agent.chaos-probes-hardening`, 122 → 124 probes — extracting a clean `chaos_probes_v178.clj` or keeping `< 500 LOC`!):**
  - `:list-files-prunes-vendor-bounds-depth-and-hides-secrets`
  - `:search-files-only-returns-distinct-matching-paths`
