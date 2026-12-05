# ADR 0070 — CVE-2026-26268 `.git`/Hooks Write Protection & Subagent Depth Cap + Read-Only Explore Mode (`v1.54.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.54.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Codex CLI, OpenCode, Cursor 2.5+)

## 1. Context & Problem Statement

Auditing `bb-agent.tool.path` and `bb-agent.subagent` against 2026 coding agent security advisories (CVE-2026-26268 / "GitSpawn" workspace control-file RCE) and multi-agent recursion controls exposed two high-impact hardening gaps:

1. **Workspace Control-File RCE Vector (`tool/path.clj:66–79`):**
   `protected-write-path?` shielded `theseus-protected-paths`, `~/.aws/credentials`, `~/.netrc`, `~/.gnupg`, and `~/.ssh/{authorized_keys,config}`, **but did not block `write_file` or `edit_file` from writing to `.git/hooks/*`, `.git/config`, `.theseus/hooks.edn`, or `<home>/hooks.edn`**. Under prompt injection from an untrusted repository, an agent could plant a malicious `.git/hooks/pre-commit`, rewrite `core.hooksPath` in `.git/config`, or tamper with deterministic `.theseus/hooks.edn` guards to achieve deferred RCE on the host machine.
2. **Unbounded Subagent Nesting & Missing Read-Only Explore Mode (`subagent.clj:139–175`):**
   - When `:subagent/allow-nesting true` was set, `run-subagent!` had no `max-depth` ceiling — allowing unbounded recursive fan-out.
   - `run-subagent!` lacked a `:read_only true` option to spawn a fast read-only Explore subagent fenced by `modes/tool-allowed?` (`:mode :plan`) in `autonomy_wiring/pre-tool-gate`.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / Cursor 2.5+ / Codex CLI (2026) | Theseus `v1.53.0` | Theseus `v1.54.0` (Target) |
|---|---|---|---|---|
| **Block writes to `.git/hooks/*` & `.git/config`** | Hardened control paths | Explicit denylist (post CVE-2026-26268) | **No — writable via `write_file`/`edit_file`** | **Yes — symlink-resolved `git-control-write-path?` in `protected-write-path?`** |
| **Block writes to agent hook configs (`.theseus/hooks.edn`, `<home>/hooks.edn`)** | Protected config | Blocks `.claude/settings.json` tampering | **No** | **Yes — `hook-config-write-path?` in `protected-write-path?`** |
| **Hard `:subagent/max-depth` ceiling when nesting enabled** | Bounded orchestration | Claude Code (5), Codex CLI (1) | **No — unbounded when `:subagent/allow-nesting true`** | **Yes — default `:subagent/max-depth 3`, fail-closed when `(>= depth max-depth)`** |
| **Read-only Explore subagent (`:read_only true`)** | Scoped worker | Built-in `Explore` read-only agent | **No — always inherits `:code` write mode** | **Yes — sets `:mode :plan` on child cfg, enforcing read-only tool fence** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Symlink-Resolved Control-File Write Guard (`tool/path.clj`):**
   - *How it works:* Add `git-control-write-path?` (matching canonical path components containing `[".git" "config"]` or `[".git" "hooks"]`) and `hook-config-write-path?` (matching `[".theseus" "hooks.edn"]` or `(safe-canonical (fs/path (config/home) "hooks.edn"))`) into `protected-write-path?`. Because `write-file!` and `edit-file!` both check `protected-write-path?` after `safe-canonical` symlink resolution, direct paths AND symlinks pointing to `.git/hooks/*`, `.git/config`, or `hooks.edn` are refused fail-closed (`:executed? false`).
   - *Benefits:* Neutralizes the CVE-2026-26268 / GitSpawn trust-handoff class across both `write_file` and `edit_file` while keeping normal `.git` read/status operations untouched.
   - *Trade-offs:* Legitimate changes to `.git/config` or `.theseus/hooks.edn` must be made by the owner directly (or via explicit `hooks/save-project-hooks!`), never silently by an LLM tool call.
2. **Subagent Max-Depth Ceiling & Read-Only Mode (`subagent.clj`):**
   - *How it works:* Read `max-depth (max 1 (long (or (:subagent/max-depth cfg) 3)))` in `run-subagent!`; refuse fail-closed when `(and allow-nesting? (>= depth max-depth))`. Accept `:read_only` in `run-subagent!` args; when truthy, assoc `:mode :plan` onto `child-cfg` (and return `:read-only? true` in the result map) so `autonomy_wiring/pre-tool-gate` blocks all mutating tools inside the child turn.
   - *Benefits:* Prevents exponential subagent recursion storms and gives coordinators a safe Explore subagent for codebase research with zero new modules or dependencies.
   - *Trade-offs:* Zero.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **`.git/hooks`, `.git/config` & `hooks.edn` write guard** | **10/10** (closes CVE-2026-26268 / GitSpawn host RCE class) | **10/10** (~18 LOC in `tool/path.clj`) | **1/10** (pure path predicate, symlink-aware) | Zero — owner edits unaffected | **SHIP NOW** |
| **Subagent `:subagent/max-depth` + `:read_only` mode** | **9/10** (stops runaway recursion + unlocks Explore subagent) | **10/10** (~12 LOC in `subagent.clj`) | **1/10** (reuses existing `:mode :plan` fence) | Zero | **SHIP NOW** |
| **OS-level Seatbelt/Bubblewrap process sandbox wrapper** | 8/10 | 2/10 (OS-specific profiles, breaks local dev tools) | 9/10 | High — platform fragility | **DEFER** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v154_git_control_write_guard_and_subagent_bounds_test.clj` (isolated temp dir, registered in `bb.edn`) verifying:
   - `write_file` and `edit_file` refuse `.git/config`, `.git/hooks/pre-commit`, `.theseus/hooks.edn`, `<home>/hooks.edn`, and a symlink pointing into `.git/hooks/post-checkout` (`:status :error`, `:executed? false`).
   - Normal source files (e.g., `src/hooks.clj`, `config.clj`) remain writable.
   - `subagent/run-subagent!` refuses when `:subagent/allow-nesting true` and `(:subagent/depth cfg) >= (:subagent/max-depth cfg)` (default `3`), and propagates `:mode :plan` when `:read_only true` is passed.
2. **Implementation:** Update `src/bb_agent/tool/path.clj` and `src/bb_agent/subagent.clj`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (74 → **76 probes**):
   - `:write-and-edit-block-git-hooks-config-and-hook-tampering`
   - `:subagent-enforces-max-depth-and-read-only-mode`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
