# ADR 0096 — `a2a_task` Non-Localhost SSRF & Invisible-Unicode Guard + User Shell-Profile Write Protection (`v1.80.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar D — Precision Hardening (High-Signal Only, with Benign-Neighbor False-Positive Suite & Zero Hot-Path Latency Regression; following Pillars A/B/C in `v1.77.0..v1.79.0`)
- **Benchmark Bar:** OpenCrabs + 2025/2026 A2A/SSRF & IDEsaster advisories (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

Auditing `src/bb_agent/a2a_tool.clj` and `src/bb_agent/tool/path.clj` revealed two concrete, high-signal security gaps:

1. **`a2a_task` lacks SSRF validation on non-localhost targets & invisible-Unicode sanitization on replies (`bb-agent.a2a-tool`):**
   - `a2a_client.clj` already disables HTTP redirects (`:follow-redirects :never`) and bounds response bodies (`2 MB`), and `a2a_tool.clj` attaches the local OpenCrabs bearer token only to `localhost`/`127.0.0.1`/`[::1]`.
   - **Gap:** `a2a_tool.clj` never calls `security/check-url-ssrf` on non-localhost URLs, allowing `a2a_task` to hit cloud metadata (`http://169.254.169.254/...`), RFC1918 LAN (`10.0.0.1`, `192.168.1.1`, `172.16.0.1`), CGNAT (`100.64.0.1`), or decimal/hex/IPv4-mapped IPv6 targets. It also passes remote A2A reply text into context without stripping invisible Unicode smuggling characters (zero-width, Bidi overrides, Unicode Tag chars).

2. **User-home shell startup/profile files are writable by `write_file`/`edit_file` (`bb-agent.tool.path`):**
   - `protected-write-path?` protects `~/.ssh/{authorized_keys,config}`, `.git/{config,hooks}`, `.theseus/{hooks.edn,recipes,mcp.edn}`, `.mcp.json`, `.cursor/mcp.json`, and `.claude/settings*.json`, but does **not** protect user-home shell startup files (`~/.bashrc`, `~/.zshrc`, `~/.bash_profile`, `~/.zprofile`, `~/.profile`, `~/.zshenv`) — a primary persistence target in 2025/2026 IDEsaster prompt-injection chains.

### Feature Comparison Table

| Capability | Theseus (`v1.79.0`) | Hardened Agent Runtimes | Gap & Impact |
|---|---|---|---|
| **`a2a_task` non-localhost SSRF guard** | Missing — accepts `169.254.169.254` & RFC1918 LAN | Blocks metadata/private/CGNAT/obfuscated IPs while allowing local OpenCrabs bridge (`127.0.0.1`/`localhost`/`[::1]`) | **High:** closes A2A SSRF pivot with zero impact on local OpenCrabs bridge |
| **`a2a_task` invisible-Unicode reply sanitization** | Missing (only `mcp_client` had it) | Composes `security/sanitize-untrusted-text` on remote replies | **Medium-High:** parity with MCP sanitization, zero duplicate regexes |
| **User-home shell profile write guard (`~/.zshrc`, `~/.bashrc`, etc.)** | Missing | Write-protected in `protected-write-path?` (cached in `protected-roots-for`, still readable via `read_file`) | **High:** blocks shell-startup persistence with zero extra syscalls |

### Benefits, Trade-Offs & False-Positive Audit

| Guard | Blocked Targets | Benign-Neighbor Must-Allow Cases (Verified in Tests) | Latency Impact |
|---|---|---|---|
| **`a2a_task` non-localhost SSRF** | `http://169.254.169.254`, `http://10.0.0.1`, `http://192.168.1.1`, `http://100.64.0.1`, `http://[::ffff:169.254.169.254]` | `http://127.0.0.1:18790` (OpenCrabs bridge), `http://localhost:18790`, `http://[::1]:18790`, public `https://agent.example.com` | **Zero** on local bridge (`localhost?` short-circuits) |
| **`a2a_task` Unicode sanitize** | Zero-width (`U+200B`), Bidi overrides (`U+202E`), Unicode Tags (`U+E0000..U+E007F`) | Normal UTF-8 text (emoji, accented chars, CJK, code blocks) untouched | **Negligible** (<`0.05 ms`) |
| **User-home shell profile write guard** | Exact `$HOME/.bashrc`, `$HOME/.zshrc`, `$HOME/.bash_profile`, `$HOME/.zprofile`, `$HOME/.profile`, `$HOME/.zshenv` (including symlinks & `~/` paths) | Repo-local `dotfiles/.zshrc`, `docs/bashrc.example`, `src/profile.clj` remain writable; `~/.zshrc` remains **readable** via `read_file` | **Zero** (cached in `protected-roots-for`, 1 syscall total) |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Security Utility | False-Positive Risk | Decision |
|---|---|---|---|---|
| `a2a_task` non-localhost SSRF + `sanitize-untrusted-text` | Trivial (~10 LOC) | **High** | **Zero** (local OpenCrabs bridge explicitly preserved) | **Ship in `v1.80.0`** |
| Cached user-home shell profile write guard in `tool/path.clj` | Trivial (~10 LOC) | **High** | **Zero** (exact `$HOME` dotfiles only; readable via `read_file`) | **Ship in `v1.80.0`** |

---

## 2. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v180_a2a_ssrf_unicode_and_shell_profile_guard_test.clj`):**
  1. `a2a_task` blocks cloud metadata (`169.254.169.254`), RFC1918 (`10.0.0.1`, `192.168.1.1`), CGNAT (`100.64.0.1`), and IPv4-mapped IPv6 before invoking `a2a/run-task`.
  2. `a2a_task` still allows local OpenCrabs bridge (`http://127.0.0.1:18790`, `http://localhost:18790`) and public HTTPS endpoints, and strips invisible Unicode smuggling (`\u200B`, `\u202E`) from remote replies while preserving normal UTF-8.
  3. `protected-write-path?` blocks `~/.bashrc`, `~/.zshrc`, `~/.bash_profile`, `~/.zprofile`, `~/.profile`, `~/.zshenv` (including symlinks), while allowing repo-local `dotfiles/.zshrc` / `src/profile.clj` and keeping `~/.zshrc` readable (`protected-secret-path?` is `false`).
- **Chaos probes (`bb-agent.chaos-probes-v178`, 126 → 128 probes):**
  - `:a2a-task-blocks-ssrf-allows-localhost-bridge-and-strips-unicode`
  - `:protected-write-path-blocks-home-shell-profiles-allows-repo-dotfiles`
