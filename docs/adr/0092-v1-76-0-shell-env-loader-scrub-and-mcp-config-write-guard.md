# ADR 0092 — Subprocess Linker/Startup Env Hijack Scrub (`sanitized-shell-env`) & MCP Config Write Protection (`protected-write-path?`) (`v1.76.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Pillar:** Pillar D — Precision Hardening (High-Signal Only, with Benign-Neighbor False-Positive Suite & Zero Hot-Path Latency Regression; following Pillars A/B/C in `v1.73.0..v1.75.0`)
- **Benchmark Bar:** OpenCrabs + 2025/2026 coding-agent sandbox advisories (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

Auditing `src/bb_agent/tool/process.clj` and `src/bb_agent/tool/path.clj` against 2025–2026 coding-agent sandbox escape advisories revealed two concrete, high-signal gaps:

1. **Dynamic-linker & shell-startup env vars pass through `sanitized-shell-env` (`bb-agent.tool.process`):**
   - `sanitized-shell-env` strips daemon secret env vars (`OPENAI_API_KEY`, `TELEGRAM_BOT_TOKEN`, etc.) across `shell`, `git_status`, `hooks`, and `recipes`, but inherits `LD_PRELOAD`, `LD_LIBRARY_PATH`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `DYLD_FRAMEWORK_PATH`, `DYLD_FORCE_FLAT_NAMESPACE`, `BASH_ENV`, `ENV`, `CDPATH`, `IFS`, `PROMPT_COMMAND`, `ZDOTDIR`, `GIT_SSH_COMMAND`, `GIT_PROXY_COMMAND`, `GIT_ASKPASS`, and `SSH_ASKPASS` verbatim.
   - If any of these are present in the parent environment, every child process spawned by the agent can be hijacked before the intended binary executes.

2. **MCP server & agent settings configs are writable by `write_file`/`edit_file` (`bb-agent.tool.path`):**
   - `protected-write-path?` already blocks `.git/config`, `.git/hooks/*`, `.theseus/hooks.edn`, `<home>/hooks.edn`, `.theseus/recipes/*`, `<home>/recipes/*`, and `~/.ssh/{authorized_keys,config}`, but does **not** block agent-executed MCP/settings configs (`.mcp.json`, `.theseus/mcp.edn`, `<home>/mcp.edn`, `.cursor/mcp.json`, `.claude/settings.json`, `.claude/settings.local.json`).
   - A prompt injection in an untrusted repo could plant a malicious STDIO MCP server in `.mcp.json` or `<home>/mcp.edn` and execute arbitrary code on the next session load.
   - Bonus speed improvement: `protected-write-path?` still called `safe-canonical` on `~/.ssh`, `<home>/hooks.edn`, and `<home>/recipes` on every call instead of reusing `protected-roots-for` (cached in `v1.73.0`).

### Feature Comparison Table

| Capability | Theseus (`v1.75.0`) | Hardened Agent Runtimes | Gap & Impact |
|---|---|---|---|
| **Linker/startup env scrub (`LD_PRELOAD`, `DYLD_INSERT_LIBRARIES`, `BASH_ENV`, `GIT_SSH_COMMAND`, etc.)** | Absent — only secret env vars stripped | Explicitly stripped before subprocess spawn | High: closes loader & startup-script hijacking across `shell`, `git_status`, `hooks`, `recipes` |
| **MCP/agent config write protection (`.mcp.json`, `mcp.edn`, `.cursor/mcp.json`, `.claude/settings*.json`)** | Absent — only `.git/hooks`, `hooks.edn`, `recipes/*` protected | Protected against agent `write_file`/`edit_file` (still readable via `read_file`) | High: closes prompt-injected STDIO MCP persistence |
| **Cached root lookup in `protected-write-path?`** | 4 `fs/canonicalize` syscalls/call | 1 `fs/canonicalize` syscall/call via `protected-roots-for` | Medium: faster write checks with zero extra cost |

### Benefits, Trade-Offs & False-Positive Audit

| Guard | Blocked Targets | Benign-Neighbor Must-Allow Cases (Verified in Tests) | Latency Impact |
|---|---|---|---|
| **`stripped-injection-env-keys`** | `LD_PRELOAD`, `LD_LIBRARY_PATH`, `DYLD_INSERT_LIBRARIES`, `DYLD_LIBRARY_PATH`, `DYLD_FRAMEWORK_PATH`, `DYLD_FORCE_FLAT_NAMESPACE`, `BASH_ENV`, `ENV`, `CDPATH`, `IFS`, `PROMPT_COMMAND`, `ZDOTDIR`, `GIT_SSH_COMMAND`, `GIT_PROXY_COMMAND`, `GIT_ASKPASS`, `SSH_ASKPASS` | `PATH`, `HOME`, `LANG`, `TMPDIR`, `GOPATH`, `CARGO_HOME`, `NODE_ENV`, `GIT_AUTHOR_NAME`, `GIT_COMMITTER_EMAIL`, `USER` | **Zero** (O(1) set lookup inside existing `remove`) |
| **`mcp-config-write-path?`** | `.mcp.json`, `.theseus/mcp.edn`, `<home>/mcp.edn`, `.cursor/mcp.json`, `.claude/settings.json`, `.claude/settings.local.json` (write-only; still readable!) | `src/bb_agent/mcp_client.clj`, `docs/mcp.md`, `package.json`, `config.json`, `settings.json` (at repo root, outside `.claude/`), `README.md` | **Net faster** (reusing cached `protected-roots-for`) |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Security Utility | False-Positive Risk | Decision |
|---|---|---|---|---|
| Linker/startup env scrub in `sanitized-shell-env` | Trivial (~15 LOC) | **High** (covers `shell`, `git_status`, `hooks`, `recipes` at once) | **Zero** | **Ship in `v1.76.0`** |
| MCP/agent config write protection + cached root reuse in `protected-write-path?` | Low (~25 LOC) | **High** (blocks STDIO MCP persistence, keeps `read_file` open) | **Zero** (exact filenames/pairs only) | **Ship in `v1.76.0`** |

---

## 2. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v176_env_hijack_and_mcp_write_guard_test.clj`):**
  1. `sanitized-shell-env` strips all linker/startup/git-exec injection vars (`LD_PRELOAD`, `DYLD_INSERT_LIBRARIES`, `BASH_ENV`, `ENV`, `PROMPT_COMMAND`, `ZDOTDIR`, `GIT_SSH_COMMAND`, `GIT_ASKPASS`, etc.) while preserving benign dev vars (`PATH`, `HOME`, `GOPATH`, `NODE_ENV`, `GIT_AUTHOR_NAME`, `GIT_COMMITTER_EMAIL`).
  2. `protected-write-path?` blocks `.mcp.json`, `.theseus/mcp.edn`, `<home>/mcp.edn`, `.cursor/mcp.json`, `.claude/settings.json`, `.claude/settings.local.json` (including via symlinks) and refuses `write_file` / `edit_file`.
  3. Benign neighbors (`src/mcp_client.clj`, `docs/mcp.md`, `package.json`, root `settings.json`, `config.json`) remain writable, and `.mcp.json` remains **readable** via `read_file`.
  4. Micro-benchmark confirming `protected-write-path?` stays sub-`0.02 ms/op`.
- **Chaos probes (`bb-agent.chaos-probes-hardening`, 118 → 120 probes):**
  - `:shell-env-strips-linker-and-startup-hijack-vars`
  - `:protected-write-path-blocks-mcp-configs-allows-benign-neighbors`
