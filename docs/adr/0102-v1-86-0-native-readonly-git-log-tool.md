# ADR 0102 — Native Read-Only `git_log` Tool (Argv-Safe, Bounded History & Read-Only Mode Wiring) (`v1.86.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.86.0`
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 SWE-bench coding-agent harnesses: `mini-SWE-agent`, Claude Code, SWE-Explore-Bench)

---

## 1. Problem & Friction Statement

In `v1.85.0`, Theseus had native read-only `git_status` and `git_diff` (`v1.82.0`), but **no native `git_log` tool**:

1. **Read-only modes (`:review`, `:architect`, `:research`) were blind to commit history:** Because `shell` is fenced out of read-only modes, agents investigating regressions (*"when and why did this function change?"*) could not inspect recent commits or file history at all.
2. **Unbounded `shell` `git log` context floods:** In `:build` mode, calling `shell` with `git log` required approval/shell overhead and risked dumping hundreds of kilobytes of commit history into context.
3. **Flag-injection surface:** Raw shell `git log` permits `--exec`, `--output`, or unquoted ref/path injection; a native argv-only tool eliminates shell parsing completely and reuses `safe-git-ref?` + `"--"` path isolation.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | Top 2026 SWE-bench Harnesses | Theseus `v1.85.0` (Before) | Theseus `v1.86.0` (Target) |
|---|---|---|---|---|
| **Native read-only `git_log`** | Structured git history tool | Bounded commit hash + subject + optional stat | Missing (requires `shell`) | Native `git_log` in `bb-agent.tool.process` |
| **Available in `:review`/`:architect`/`:research`** | Yes | Yes (Explore phase) | Blocked (`shell` denied) | Allowed in all read-only modes + `safe-auto-tools` |
| **Context-bounded history (`:limit`, `:max_chars`)** | Capped commit count & bytes | Default 10 commits, truncated output | Unbounded via `shell` | `:limit` (`1..50`, default `10`) + `:max_chars` (`500..65536`, default `16000`) |
| **Flag-injection defense (`:ref`, `-- :path`)** | Argv-only | Argv-only | Shell string | Argv-only + `safe-git-ref?` + `"--"` path isolation |
| **Doom-loop read-only classification** | Read-only | Read-only | Not registered | Registered in `doom-loop/read-only-tools` |

### 2.2 Benefits & Tradeoffs

- **High cohesion & reuse:** Reuses `safe-git-ref?`, `parse-diff-max-chars`, `checked-cwd`, and `run-bounded-process!` directly from `tool/process.clj` (~42 LOC total).
- **Compact by default:** Defaults to `:limit 10` and `:oneline true` (`--oneline`), with optional `:oneline false` (`--format=%h %ad %an — %s` `--date=short`) and `:stat true` (`--stat`) when richer provenance is needed.
- **Tradeoff:** Adds one small tool schema to `tools/definitions` (already compact, high-frequency exploration primitive). Zero new `bb.edn` dependencies (Rule 19).

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Coding-Agent Utility | Risk / Latency | Verdict |
|---|---|---|---|---|
| `git-log!` handler in `tool/process.clj` | Low (~42 LOC) | High (completes Explore triad: `git_status` + `git_diff` + `git_log`) | Zero hot-path impact; argv-only | **Ship** |
| Schema, aliases, `:cwd`, modes & doom-loop wiring | Minimal (~18 LOC) | High (unblocks read-only modes & auto-approval) | Zero regression risk | **Ship** |

---

## 3. Actionable Recommendation

Implement `git_log` across `src/bb_agent/tool/process.clj`, `src/bb_agent/tools.clj`, `src/bb_agent/tool/common.clj`, `src/bb_agent/tool.clj`, `src/bb_agent/modes.clj`, and `src/bb_agent/doom_loop.clj` using Red/Green TDD (`test/bb_agent/v186_git_log_tool_test.clj`), expand `bb chaos` from **138 → 140 probes**, and certify `v1.86.0` (`100/100`).
