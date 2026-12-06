# ADR 0072 — `read_file` Auto-Pagination Cap (2,000 Lines / 64 KB) & Leading UTF-8 BOM Taint False-Positive Fix (`v1.56.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.56.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Roo Code 3.46+, OpenCode, Codex CLI)

## 1. Context & Problem Statement

Auditing `bb-agent.tool.file/read-file!` and `bb-agent.security/scan-injection` against 2026 coding agent harness file-reading bounds and encoding edge cases exposed two real-world long-horizon failure modes:

1. **Unbounded Full-File `read_file` Context Blowups (`tool/file.clj:190–198`):**
   When an agent invoked `read_file` without `start_line`/`end_line` on any file under `max-read-bytes` (1 MB) — e.g., a 10,000-line log, 400 KB lockfile, or generated JSON dump — `read-file!` returned the entire 400,000-character body in a single tool result, blowing past working-memory budgets and triggering emergency history eviction.
2. **Leading UTF-8 BOM Triggers Hard-Blocking `:zero-width-chars` Taint (`security.clj:43–44`):**
   `zero-width-re` included `\uFEFF`, which is in `hard-blocking-signals` (`:zero-width-chars`). Reading any standard Windows/UTF-8 file beginning with a byte-0 UTF-8 BOM (`\uFEFF`) triggered `:zero-width-chars` in `scan-injection`, hard-gating every subsequent `write_file`, `edit_file`, and `shell` call in the turn behind approval even though byte-0 `\uFEFF` is a standard encoding header, not Unicode smuggling.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / Roo Code 3.46+ / OpenCode (2026) | Theseus `v1.55.0` | Theseus `v1.56.0` (Target) |
|---|---|---|---|---|
| **Default `read_file` line/byte cap when no range specified** | Bounded context reads | 2,000 lines / ~64 KB cap with pagination hint | **No — returns up to 1 MB verbatim** | **Yes — caps default reads at `2000` lines / `65536` bytes with `:truncated? true`, `:total-lines`, `:end-line`, and `:pagination/hint`** |
| **Safe interaction with `write_file` full-read guard** | Refuses overwrite of partial read | Refuses overwrite of partial read | Marks any range-less read as fully read | **Never calls `mark-fully-read!` when auto-truncated (prevents clobbering unseen tail!)** |
| **Normal source files (`<= 2000` lines and `<= 64 KB`)** | Full read | Full read | Full read | **100% unchanged (full read + SHA-256 snapshot)** |
| **Leading byte-0 UTF-8 BOM (`\uFEFF`) in `scan-injection`** | Does not brick coding turns | Normal encoding header | **False-positive `:zero-width-chars` hard-block** | **Ignores single leading byte-0 `\uFEFF`; still catches mid-text `\uFEFF`, zero-width, Bidi, and Unicode Tag chars** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Default `read_file` Auto-Pagination (`tool/file.clj`):**
   - *How it works:* Define `default-max-read-lines` (`2000`) and `default-max-read-chars` (`65536`). When `read-file!` is called *without* `start_line`/`end_line` and either `(> (count lines) default-max-read-lines)` or `(> (count full) default-max-read-chars)`, slice the leading lines up to both caps, emit `:truncated? true`, `:start-line 1`, `:end-line N`, `:total-lines total`, and `:pagination/hint` telling the model the exact `start_line`/`end_line` to continue reading — and deliberately skip `mark-fully-read!` so `write_file` refuses to overwrite a file whose tail the agent has not seen.
   - *Benefits:* Stops 400 KB lockfiles/logs from wrecking a turn's context window in one call, while keeping every normal source file (`<= 2000` lines and `<= 64 KB`) completely untouched.
   - *Trade-offs:* Agents reading a 3,000-line file need 2 paginated `read_file` calls or `search` — which is strictly better for attention and token cost.
2. **Byte-0 UTF-8 BOM Exemption in `scan-injection` (`security.clj`):**
   - *How it works:* In `scan-injection`, check `zero-width-re` against `(if (str/starts-with? s "\uFEFF") (subs s 1) s)` so a standard leading UTF-8 BOM never false-triggers `:zero-width-chars`, while any mid-text `\uFEFF`, `\u200B-\u200F`, Bidi override, or Unicode Tag character is still caught and hard-gated.
   - *Benefits:* Eliminates false-positive security bricks when coding on Windows/BOM files (complementing `v1.55.0`'s CRLF+BOM `edit_file` fidelity).
   - *Trade-offs:* Zero — a single byte-0 BOM cannot smuggle hidden instructions.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **`read_file` 2,000-line / 64 KB default auto-pagination** | **9/10** (prevents single-call context-window blowups + protects unseen tail from `write_file`) | **10/10** (~22 LOC in `tool/file.clj`) | **2/10** (pure slice helper) | Zero on normal files `<= 2000` lines & `<= 64 KB` | **SHIP NOW** |
| **Leading byte-0 UTF-8 BOM exemption in `scan-injection`** | **8/10** (fixes hard-block false positive on BOM files) | **10/10** (~3 LOC in `security.clj`) | **1/10** | Zero — mid-text `\uFEFF` still flagged | **SHIP NOW** |
| **Custom HTTP DNS-pinning client for `browser_read`** | 6/10 | 3/10 (`browser_read` delegates to BrowserOS MCP, not Java HTTP) | 8/10 | N/A — wrong layer | **REJECT** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v156_read_pagination_and_bom_taint_test.clj` (isolated temp dir, registered in `bb.edn`) verifying:
   - `read_file` without `start_line`/`end_line` on a 2,500-line file returns lines `1..2000` with `:truncated? true`, `:total-lines 2500`, `:end-line 2000`, `:pagination/hint`, and does NOT mark the file as `was-fully-read?` (so `write_file` refuses overwrite).
   - `read_file` without range on a > 64 KB single-line/dense file auto-truncates safely under the char cap with `:truncated? true`.
   - Normal files (`<= 2000` lines and `<= 64 KB`) still return full content with `was-fully-read?` true and `:truncated?` nil.
   - `security/scan-injection` returns `{:suspicious? false :signals []}` on `"\uFEFF(ns win.bom)\n"`, while still flagging mid-text `\uFEFF` and `\u200B` as `:zero-width-chars`.
2. **Implementation:** Update `src/bb_agent/tool/file.clj` and `src/bb_agent/security.clj`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (78 → **80 probes milestone!**):
   - `:read-file-auto-paginates-large-files-without-marking-fully-read`
   - `:security-allows-leading-utf8-bom-blocks-midtext-zero-width`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
