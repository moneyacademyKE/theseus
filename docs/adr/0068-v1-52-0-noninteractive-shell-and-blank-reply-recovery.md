# ADR 0068 — Non-Interactive Shell Hang Prevention (`:in ""` + Env Guards) & Blank-Reply Loop Recovery (`v1.52.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.52.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Codex CLI, OpenCode, Command Code, PydanticAI)

## 1. Context & Problem Statement

Auditing `bb-agent.tool.process/run-shell!` and `bb-agent.core/run-turn!` against 2026 coding agent harness hang & silent-stop reports exposed two concrete runtime failure modes in Theseus:

1. **Interactive Shell Hangs (`tool/process.clj:54–78`):**
   - `p/process` was invoked without `:in ""` (closed stdin / DEVNULL). Any shell command that reads from stdin (`read`, `cat`, `git` credential prompt, `ssh`, interactive CLI confirmation) blocked until the full shell timeout (`30–120s`) instead of receiving instant EOF.
   - `sanitized-shell-env` stripped secrets, but did not inject non-interactive environment guards (`CI=true`, `GIT_TERMINAL_PROMPT=0`, `GIT_PAGER=cat`, `PAGER=cat`, `DEBIAN_FRONTEND=noninteractive`, `PIP_DISABLE_PIP_VERSION_CHECK=1`). Commands like `git log`, `git diff`, or `git fetch` against unauthenticated remotes could open `less` or prompt on `/dev/tty` and stall.
2. **Blank-String Silent-Stop Bug (`core.clj:898`):**
   - `core.clj` already has a complete empty-response recovery path (`reasoning-nudge-message` + `ti/synthesize-silent-receipt` at lines 1123–1153), **but gated it on `(if-let [content (:content response)] ...)`**.
   - In Clojure, `""` and `"   \n  "` are truthy! When OpenAI-compatible routers or reasoning models return `{:role :assistant :content "" :tool/requests []}`, `core.clj` took the truthy branch and silently completed the turn with an empty string instead of nudging the model or synthesizing a receipt.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / OpenCode / Codex CLI (2026) | Theseus `v1.51.0` | Theseus `v1.52.0` (Target) |
|---|---|---|---|---|
| **Closed stdin (`DEVNULL` / `:in ""`) on shell** | Non-interactive stdin | `stdin=DEVNULL` | **No — omitted `:in`, waits until timeout** | **Yes — `:in ""` on `p/process` (instant EOF)** |
| **Non-interactive env (`CI`, `GIT_TERMINAL_PROMPT`, `PAGER`, `GIT_PAGER`, `DEBIAN_FRONTEND`)** | Non-interactive defaults | Standard defense block | **No — only strips secret keys** | **Yes — merges `non-interactive-shell-env` in `sanitized-shell-env`** |
| **Secret env scrubbing (`*_API_KEY`, `*_SECRET`, etc.)** | Yes | Sandbox/scrub | Yes (`v1.42.0`) | Preserved (secrets stripped first, non-interactive guards applied cleanly) |
| **Empty/blank assistant reply (`""` / `"  \n"`) recovery** | Detects empty text | One-shot continuation nudge | **Only handled `nil`, NOT `""` or whitespace** | **Yes — `(when-not (str/blank? (:content response)) ...)` activates nudge + receipt synthesis** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Closed Stdin + Non-Interactive Env Defense (`tool/process.clj`):**
   - *How it works:* Define `non-interactive-shell-env` (`{"CI" "true", "GIT_TERMINAL_PROMPT" "0", "GIT_PAGER" "cat", "PAGER" "cat", "DEBIAN_FRONTEND" "noninteractive", "PIP_DISABLE_PIP_VERSION_CHECK" "1"}`) and merge it into `sanitized-shell-env` after stripping secret keys. Pass `:in ""` in `run-shell!`'s `p/process` options.
   - *Benefits:* Commands waiting on stdin return EOF in milliseconds instead of stalling for 30–120 seconds; `git` never opens `less` or blocks on password prompts; CLI tools suppress interactive confirmation prompts and progress-bar spam.
   - *Trade-offs:* None for non-interactive agent shell execution — agents cannot type into a live TTY anyway. Commands that explicitly pipe stdin inside `sh -c` (`echo hi | cat`, heredocs `<< 'EOF'`) still work identically because the shell sets up its own internal pipes.
2. **Blank-String Recovery Gate (`core.clj`):**
   - *How it works:* Replace `(if-let [content (:content response)]` with `(if-let [content (when-not (str/blank? (:content response)) (:content response))]`.
   - *Benefits:* Unlocks the existing `reasoning-nudge-message` and `ti/synthesize-silent-receipt` machinery for `""` and whitespace-only assistant replies, preventing silent empty-turn abandonment on OpenAI-compatible routers (including `infered/*`).
   - *Trade-offs:* Zero — a legitimately blank assistant reply with zero tool calls is never a useful final answer.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **Closed stdin (`:in ""`) + non-interactive env guards** | **9/10** (eliminates entire class of 30–120s interactive shell hangs) | **10/10** (~12 LOC in `tool/process.clj`) | **1/10** (pure data map + 1 option) | Zero — internal shell pipes/heredocs unaffected | **SHIP NOW** |
| **Blank-string (`""`/whitespace) reply recovery** | **9/10** (fixes silent-stop bug on routers returning `:content ""`) | **10/10** (1-line fix activating existing nudge/receipt path) | **1/10** | Zero | **SHIP NOW** |
| **Full PTY emulation for interactive shells** | 5/10 | 3/10 | 9/10 | High — native deps, zombie PTYs, hangs | **REJECT** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v152_noninteractive_shell_and_blank_reply_test.clj` (isolated temp `config/home`, registered in `bb.edn`) verifying:
   - `sanitized-shell-env` injects `CI=true`, `GIT_TERMINAL_PROMPT=0`, `GIT_PAGER=cat`, `PAGER=cat`, `DEBIAN_FRONTEND=noninteractive` (even overriding `PAGER=less`), while still stripping secret env keys.
   - `run-shell!` with `read x` or `cat` returns immediately (well under `timeout-ms`, `:timed-out?` nil) instead of hanging, while `printf 'hello' | cat` still prints `hello`.
   - `core/run-turn!` recovers when a provider returns `{:role :assistant :content "" :tool/requests []}` or `{:content "   \n "}` by sending a reasoning nudge and succeeding on the next round (never finishing with `""`).
2. **Implementation:**
   - Update `src/bb_agent/tool/process.clj`: add `non-interactive-shell-env`, merge into `sanitized-shell-env`, pass `:in ""` to `p/process` in `run-shell!`.
   - Update `src/bb_agent/core.clj`: treat blank `:content` as absent at line 898 so empty-response nudge/receipt recovery triggers.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (70 → **72 probes**):
   - `:shell-closes-stdin-and-sets-noninteractive-env`
   - `:core-recovers-from-blank-assistant-reply`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
