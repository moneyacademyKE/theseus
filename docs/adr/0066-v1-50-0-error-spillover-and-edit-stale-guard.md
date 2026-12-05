# ADR 0066 — Failing-Command ACI Spillover (`stdout`/`stderr`) & `edit_file` SHA-256 Stale-Read Guard (`v1.50.0`)

- **Status:** Accepted
- **Date:** 2026-12-05
- **Target Release:** `v1.50.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Codex CLI, OpenCode, OpenHands, Roo Code 3.46+)

## 1. Context & Problem Statement

Two real-world long-horizon execution hazards were exposed by auditing Theseus's live tool execution seams against 2026 coding agent harnesses:

1. **Complecting Exit Status with Output Compression (`autonomy_wiring.clj:207`):**
   `bb-agent.aci` already implements semantic distillers for failing test runners (`clojure.test`, `node:test`, `pytest`, `cargo test`, `go test`, `jest`), stack-trace frame deduplication, and file-backed output offloading (`aci/offload-output!`). However, `autonomy_wiring/post-tool-pipeline` gated compression on `(= :ok (:status result))` and only inspected `:stdout` and `:output`. Because `tool.process/run-shell!` returns `:status :error` on any non-zero exit code, **every failing test suite, compiler error, or stack trace bypassed ACI distillation and file-backed spillover completely**, and oversized `:stderr` was never compressed even on `:ok` commands. On long-horizon runs, a single failing build/test command dumped 40–100 KB of raw logs directly into the context window.
2. **Asymmetric Stale-Read Protection on `edit_file` (`tool/file.clj:372–432`):**
   `v1.49.0` (ADR `0065`) introduced SHA-256 content-hash stale-read protection on `write-file!` and wired `:session/id` into `edit_file`, refreshing snapshots after `edit-file!`. However, `edit-file!` itself never checked `(externally-modified? sid target)` before mutating disk. If a session read a file in full and a human, daemon, or parallel subagent modified it externally before the session issued a `start_line..end_line` or fuzzy/text `edit_file`, line numbers shifted silently and `edit-file!` could patch the wrong lines.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | OpenHands / Roo Code 3.46+ / Claude Code (2026) | Theseus `v1.49.0` | Theseus `v1.50.0` (Target) |
|---|---|---|---|---|
| **ACI compression on `:ok` `shell`/`search`/`repo_map`** | Preflight budgeting + RTK | File-backed artifact spillover | Yes (`stdout`/`output` only) | Yes (`stdout`/`stderr`/`output`) |
| **ACI compression & spillover on `:error` (non-zero exit) `shell`** | Budgets error logs | Intercepts `CmdOutputObservation` regardless of exit code | **No — completely bypassed when `:status :error`** | **Yes — compresses & offloads both `:stdout` and `:stderr` on `:ok` and `:error`** |
| **Exit-code diagnosis fidelity** | Pattern-based hints | Structured exit hints | Runs after compression | Runs on raw scrubbed output *before* compression so hints never miss dropped lines |
| **SHA-256 stale-read guard on `write_file`** | `read_state.rs` | Freshness check before write | Yes (ADR `0065`) | Yes |
| **SHA-256 stale-read guard on `edit_file`** | Enforces read freshness | Rejects stale edits before patching | **No — blind patch even if recorded SHA-256 diverged** | **Yes — fail-closed `:stale-read? true` when recorded session SHA-256 diverged** |
| **Zero-read surgical `edit_file` ergonomics** | Requires prior read | Varies | Allowed when no snapshot recorded | Preserved (`externally-modified?` returns `false` when no prior full-read snapshot exists) |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Status-Agnostic ACI Compression & `:stderr` Spillover (`autonomy_wiring.clj`):**
   - *How it works:* Extract a cohesive helper `compress-tool-field` applied across `[:stdout :stderr :output]` for `#{"shell" "search" "repo_map"}` whenever `(:status result)` is `:ok` or `:error` (skipping `:denied` results, which carry no large command output). Run `aci/diagnose-exit` *before* compression so exit-code diagnostics inspect the full scrubbed stderr/stdout. When any field exceeds `:aci/threshold` (default `4000` chars), distill via `aci/compress-tool-output`, persist full raw payload to disk via `aci/offload-output!` (when live or `:autonomy/record-in-tests?`), and attach `:aci/compressed? true`, `:aci/ratio`, and `:aci/offload-path` (plus `:aci/stderr-offload-path` when `:stderr` spills over).
   - *Benefits:* Activates existing `clojure.test`/`pytest`/`cargo`/`node:test`/`stack-trace` distillers on the exact commands where they matter most (failing tests & builds); prevents 50 KB stderr stack traces from poisoning working memory while keeping 100% of raw bytes inspectable via `read_file`.
   - *Trade-offs:* None on small outputs (fast length check `> (count raw) thresh`). Offloaded files live in existing `aci/offload-dir` under `config/home` (already isolated in tests).
2. **`edit_file` SHA-256 External Modification Guard (`tool/file.clj`):**
   - *How it works:* In `edit-file!`, after existence/directory/size checks and before applying `apply-edit-transform`, check `(and sid (externally-modified? sid target))`. If true, refuse fail-closed with `common/error-result` carrying `{:path path :executed? false :stale-read? true}` and a clear re-read instruction.
   - *Benefits:* Closes the exact concurrency hazard left by `v1.49.0` for line-range and fuzzy edits; guarantees identical stale-read semantics across both `write_file` and `edit_file`; remains immune to identical-byte IDE-autosave `mtime` bumps.
   - *Trade-offs:* One `slurp` + SHA-256 check only when a session previously read the file in full (`< 1ms` for source files, and `edit-file!` already reads the file on the very next line).

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **Status-agnostic ACI compression + `:stderr` spillover** | **9/10** (unlocks existing distillers on every failing test/build) | **9/10** (~30 LOC in `autonomy_wiring.clj`) | **2/10** (decouples status from compression) | Very low — preserves raw bytes on disk | **SHIP NOW** |
| **`edit_file` SHA-256 stale-read guard** | **9/10** (eliminates silent line-shift corruption on concurrent edits) | **10/10** (~8 LOC reusing `externally-modified?`) | **1/10** (symmetric with `write_file`) | Zero — preserves zero-read surgical edits | **SHIP NOW** |
| **Backgrounding timed-out shell commands (OpenCode v2.3)** | 7/10 | 4/10 (requires new async job registry + poll tool) | 8/10 | High — process lifecycle leaks + new state files | **DEFER** |
| **Levenshtein fuzzy `edit_file` matcher** | 5/10 | 5/10 | 6/10 | Medium — silent mis-patching risk (already mitigated by hashline + trimmed-line fallback) | **REJECT** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v150_error_spillover_and_edit_guard_test.clj` (isolated `config/home` temp dir, registered in `bb.edn`) testing:
   - Failing `shell` (`:status :error`, exit `1`) with oversized `:stdout` (failing `clojure.test` output) and oversized `:stderr` (repeated stack trace) gets semantically distilled AND offloaded to disk, while `aci/exit-hint` still fires.
   - `edit_file` (line-range and `old_text`) refuses fail-closed (`:stale-read? true`, `:executed? false`) when the file was externally modified after `read_file`, allows identical-byte `mtime` touch, allows consecutive self-edits, and allows re-edit after re-read.
2. **Implementation:**
   - Update `src/bb_agent/autonomy_wiring.clj`: run `aci/diagnose-exit` before compression, and apply `compress-tool-field` across `[:stdout :stderr :output]` for `:ok` and `:error` results of `#{"shell" "search" "repo_map"}`.
   - Update `src/bb_agent/tool/file.clj`: enforce `(and sid (externally-modified? sid target))` in `edit-file!`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (66 → **68 probes**):
   - `:post-tool-compresses-and-offloads-error-shell-output`
   - `:edit-file-blocks-external-modification-sha256`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
