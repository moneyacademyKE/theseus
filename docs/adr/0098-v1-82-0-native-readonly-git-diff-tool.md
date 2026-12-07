# ADR 0098 — Native Read-Only `git_diff` Tool (Argv-Safe, `--no-ext-diff`, Bounded Output & Read-Only Mode Wiring) (`v1.82.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal (following Pillar A in `v1.81.0`)
- **Benchmark Bar:** OpenCrabs + Claude Code / OpenCode / Codex review-mode ergonomics (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

Inspecting `src/bb_agent/modes.clj` and `src/bb_agent/tool/process.clj` revealed a glaring workflow gap:
- `:review` mode's system overlay explicitly instructs the agent: *"Mode: Review — audit diffs for correctness, anti-slop, security, and edge cases; never mutate."*
- Yet `:review` (and `:architect`, `:research`) fences off `shell`, and Theseus only had `git_status` — **no `git_diff` tool existed**. Agents in `:review` or `:architect` mode literally could not inspect diffs without switching modes or requesting shell approval.
- Even in `:code` mode, running `shell "git diff"` goes through approval checks, shell lexer parsing, and can dump 200 KB of unfiltered diff into context.

### Feature Comparison Table

| Capability | Theseus (`v1.81.0`) | Modern Coding-Agent Harnesses | Gap & Real-World Impact |
|---|---|---|---|
| **Native read-only `git_diff` tool** | Missing — only `git_status` existed | First-class read-only diff inspection in review/architect modes | **High:** makes `:review` and `:architect` modes actually able to audit diffs |
| **Safe argv execution (`--no-ext-diff`, `--no-color`, `-- <path>`)** | N/A | Prevents flag injection (`--output=...`) and repo `.git/config` external diff-driver RCE | **High:** read-only by construction, safe to auto-approve |
| **Bounded diff output + `:stat` summary mode** | N/A | `--stat` overview + `max_chars` cap with explicit `:truncated?` + `:total-chars` | **High:** prevents giant lockfile diffs from blowing up turn context |

### Benefits & Trade-Offs

| Design Choice | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **Argv vector `["git" "diff" "--no-ext-diff" "--no-color" ...]`** | Zero shell interpolation; `--no-ext-diff` disables arbitrary external diff drivers from untrusted repos; `--` separates `:path` from flags | `:ref` is validated against `#"[A-Za-z0-9._/^~:-]+"` and must not start with `"-"`, rejecting flag injection cleanly with an actionable error. |
| **Bounded output (`max_chars`, default `16000`, clamped `500..65536`)** | Protects context window from huge diffs; `:stat true` gives a compact file-level overview first | Returns `:truncated? true` + `:total-chars` and hints to narrow with `:path` or `:stat true`. |
| **Wired into `safe-auto-tools`, `tool.clj` `:cwd`, `modes.clj` (`:architect`, `:review`, `:research`), `doom_loop.clj`** | Works seamlessly out-of-the-box in read-only and coding modes without approval friction | Read-only only; never mutates working tree or index. |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Coding-Agent Utility | Risk | Decision |
|---|---|---|---|---|
| Native read-only `git_diff` tool (`staged`, `stat`, `path`, `ref`, `max_chars`, `--no-ext-diff`) | Low (~55 LOC) | **Very High** (completes `:review` & `:architect` modes) | **Zero** (argv-only, `--no-ext-diff`, secret-scrubbed env) | **Ship in `v1.82.0`** |

---

## 2. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v182_git_diff_tool_test.clj`):**
  1. Unstaged diff, `:staged true` diff, `:stat true` summary, `:path` scoping, and `:ref "HEAD~1"` diff in an isolated temp git repo.
  2. Flag injection rejection: `:ref "--output=/tmp/pwn"` and `:ref "HEAD;rm -rf /"` return `:status :error` (`:executed? false`).
  3. Output truncation: `:max_chars 500` caps `:stdout` and sets `:truncated? true` + `:total-chars`.
  4. Wiring: `git_diff` advertised in `tools/definitions`, in `common/safe-auto-tools`, allowed in `:architect`/`:review`/`:research`, inherits session `:cwd` in `tool/handle-tool-request`, and heals `"gitDiff"` alias.
- **Chaos probes (`bb-agent.chaos-probes-v178`, 130 → 132 probes):**
  - `:git-diff-reads-staged-unstaged-and-blocks-flag-injection`
  - `:git-diff-allowed-in-review-mode-and-bounds-oversized-output`
