# ADR 0071 — Token-Aware Destructive-Git Shell Guard & CRLF/UTF-8-BOM `edit_file` Fidelity (`v1.55.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.55.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Codex CLI, OpenCode, `dcg` / `guard-git`)

## 1. Context & Problem Statement

Auditing `bb-agent.shell-lexer` and `bb-agent.tool.file` against 2026 coding agent safety & file-fidelity standards exposed two high-ROI gaps:

1. **Destructive Git Commands Missing from `shell-lexer` Safety Floor (`shell_lexer.clj:186–211`):**
   `catastrophic-command?` blocked `fork-bomb`, `disk-device-write`, `destructive-rm`, `disk-dd`, and `mkfs`, **but allowed `git reset --hard`, `git clean -f`/`-fdx`, `git checkout -- .`, `git restore .`, and `git push --force`/`-f`**. Because `shell-lexer` is token-aware and ignores quoted strings and heredocs, adding a `dangerous-git?` predicate (handling global git flags like `git -C dir ...`) blocks catastrophic working-tree/history wipes without false-positives on `echo "git reset --hard"` or `git commit -m "..."`, and without blocking safer `--force-with-lease`.
2. **CRLF & UTF-8 BOM Destruction in `edit_file` (`tool/file.clj:393–432`):**
   `apply-edit-transform` splits lines with `str/split-lines` and rejoins with `"\n"`, silently converting CRLF (`\r\n`) files to LF (`\n`) and stripping UTF-8 BOM (`\uFEFF`) on line-range and fuzzy-lines edits — causing 100%-file diff explosions on Windows/cross-platform repositories. Additionally, exact `old_text` matches failed when the file used `\r\n` and the model sent `\n`.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / Codex CLI / `dcg` (2026) | Theseus `v1.54.0` | Theseus `v1.55.0` (Target) |
|---|---|---|---|---|
| **Block `git reset --hard`, `git clean -f`, `git checkout -- .`, `git restore .`, `git push --force`/`-f`** | Safety floor | `dcg` / `guard-git` PreToolUse | **Only `git push --force` in optional regex preset hook** | **Yes — token-aware `dangerous-git?` in `shell_lexer/catastrophic-command?` (respects quotes/heredocs & `-C dir`, allows `--force-with-lease`)** |
| **Preserve CRLF (`\r\n`) line endings in `edit_file`** | Faithful write | Codex `apply_patch` preserves CRLF | **No — silently rewrites CRLF files to LF** | **Yes — normalizes to LF for matching, restores `\r\n` on write-back** |
| **Preserve UTF-8 BOM (`\uFEFF`) in `edit_file`** | Faithful write | Metadata sniff + restore | **No — BOM could be dropped or break line 1** | **Yes — strips BOM before transform, restores leading `\uFEFF` on write-back** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Token-Aware `dangerous-git?` in `shell_lexer.clj`:**
   - *How it works:* Parse `git` command tokens, skipping leading git global options (`-C <dir>`, `-c <k=v>`, `--git-dir <p>`, `--work-tree <p>`, `--no-pager`, etc.) to locate the subcommand and its arguments. Block:
     - `reset` with `--hard`
     - `clean` with `-f` / `--force` (including combined short flags like `-fd`, `-fdx`, `-fx`)
     - `push` with `-f` or `--force` (explicitly allowing `--force-with-lease` and `--force-if-includes`)
     - `checkout` / `restore` with blanket `.` target (e.g., `git checkout -- .`, `git restore .`, `git restore --staged .`)
   - *Benefits:* Protects uncommitted work (including parallel-agent edits!) and remote history deterministically at the lexer floor even when hooks are disabled, with zero false positives inside quoted commit messages or heredocs.
   - *Trade-offs:* Legitimate destructive resets must be performed by the human owner directly, matching `AGENTS.md` discipline.
2. **CRLF & UTF-8 BOM Round-Trip Preservation (`tool/file.clj`):**
   - *How it works:* Before `apply-edit-transform`, sniff `(str/starts-with? original "\uFEFF")` (`bom?`) and `(str/includes? original "\r\n")` (`crlf?`). Strip leading BOM and normalize `\r\n` → `\n` on both `original` and `:old_text`/`:new_text` so exact & fuzzy matching work seamlessly even when the model emits LF against a CRLF file. On write-back, restore `\r\n` if `crlf?` and prepend `\uFEFF` if `bom?`.
   - *Benefits:* Eliminates whole-file CRLF→LF diff noise and keeps exact `old_text` edits working on Windows-formatted repos without extra retries.
   - *Trade-offs:* Negligible (two fast string scans + conditional replace on CRLF files only).

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **Token-aware `dangerous-git?` in `shell_lexer.clj`** | **9/10** (stops irreversible workspace & history wipes) | **10/10** (~28 LOC pure fn) | **2/10** (clean subcommand parser) | Zero — quoted strings & `--force-with-lease` unaffected | **SHIP NOW** |
| **CRLF & UTF-8 BOM round-trip fidelity in `edit_file`** | **9/10** (eliminates CRLF diff explosions & exact-match misses) | **10/10** (~16 LOC pure helpers) | **1/10** (symmetric normalize/restore) | Zero on LF/no-BOM files | **SHIP NOW** |
| **External Rust `dcg` binary dependency** | 7/10 | 3/10 | 8/10 | High — violates zero-new-deps & native Babashka portability | **REJECT** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v155_destructive_git_and_crlf_bom_test.clj` (isolated temp dir, registered in `bb.edn`) verifying:
   - `shell-lexer/catastrophic-command?` blocks `git reset --hard`, `git -C repo reset --hard HEAD~1`, `git clean -fdx`, `git push --force`, `git push -f origin main`, `git checkout -- .`, and `git restore .` with `:reason :destructive-git`.
   - Safe commands (`git status`, `git push --force-with-lease`, `git checkout feature`, `echo "git reset --hard"`, `git commit -m "avoid git clean -fd"`) pass (`:catastrophic? false`).
   - `edit_file` preserves `\r\n` line endings and leading UTF-8 BOM (`\uFEFF`) across both `old_text` (even when model passes `\n` in `old_text`/`new_text`) and `start_line..end_line` edits.
2. **Implementation:** Update `src/bb_agent/shell_lexer.clj` and `src/bb_agent/tool/file.clj`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (76 → **78 probes**):
   - `:shell-lexer-blocks-destructive-git-allows-quoted-and-lease`
   - `:edit-file-preserves-crlf-and-utf8-bom`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
