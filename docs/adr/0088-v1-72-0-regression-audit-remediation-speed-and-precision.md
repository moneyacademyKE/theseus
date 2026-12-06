# ADR 0088 — Regression Audit Remediation: Speed, Precision & Workflow Friction Fixes (`v1.72.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.72.0` (112-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context

An empirical audit of the previous 20 releases (`v1.52.0`–`v1.71.0`) confirmed zero crashes or broken test suites (`774` tests / `4,224` assertions green), **but uncovered 8 concrete speed, robustness, and false-positive regressions** introduced or amplified while hardening perimeter guards. Per owner directive ("always fix problems first when you find them"), `v1.72.0` remediates all 8 regressions directly before adding any new surface.

---

## 2. Rich Hickey Gap Analysis (Before vs. After Remediation)

| # | Subsystem | Regression Found (`v1.71.0`) | Fix (`v1.72.0`) | Impact |
|---|---|---|---|---|
| 1 | `shell_lexer/dangerous-git?` | Blocked `git restore --staged .` and `git clean -fdn` (dry-run) | Allow `--staged`/`-S` (without `--worktree`/`-W`) on `git restore`, and allow `-n`/`--dry-run` on `git clean` | Eliminates daily git false positives |
| 2 | `shell_lexer/strip-heredocs` | Blocked `cat <<< "hi"`, `base64 -d <<< ...`, `python3 -c "print(1 << 4)"`, `echo "a << b"` as `:unclosed-heredoc` | Strip quoted literals before heredoc detection, ignore `<<<`, require alpha/underscore delimiter | Fixes bash here-strings & bit-shifts in `shell` & `recipes` |
| 3 | `shell_lexer/dangerous-reverse-shell?` | Blocked `bash -c 'echo /dev/tcp/1.2.3.4/80'` | Require redirection (`[<>]&?\s*/dev/(?:tcp|udp)/`) inside `sh`/`bash -c` payloads | Eliminates benign `echo` false positive |
| 4 | `atomic_io/write-atomic-file!` | 15.3× slower workspace writes (`5.069 ms/op` vs `0.331 ms/op`) due to APFS `fsync` | Keep `fsync` on `write-private-file!` (auth/config/state); restore fast `Files/write` + `ATOMIC_MOVE` on `write-atomic-file!` (git/shadow-git-backed workspace files) | Restores **15× faster** `write_file`/`edit_file` |
| 5 | `policy/scan-secrets` | `28.66 ms/op` on 64 KB clean output (20 regex passes even when 0 findings) + blocked local dev DB URLs (`@localhost`, `@127.0.0.1`) | Short-circuit `redacted` when `(empty? findings)` (~2× faster) + exclude loopback hosts from `:database-url-credential` | **~2× faster** output scanning + unblocks local dev DB commands |
| 6 | `tool.file/edit-file!` | Converted entire mixed-ending files to CRLF on a single `\r\n` | Require majority-CRLF (`2 * crlf >= lf`) before normalizing output to CRLF | Preserves LF in mixed-ending fixtures |
| 7 | `tool.file/read-file!` | Auto-paginated `>2,000`-line files could never satisfy `was-fully-read?` across chunked reads | Track per-session merged line intervals; auto-call `mark-fully-read!` once chunks cover `1..total` | Unlocks `write_file` after paginated reads |
| 8 | `web_http/cross-origin-mutation?` | `Host: deck.example.com:443` mismatched `Origin: https://deck.example.com` | Strip default `:80`/`:443` ports when comparing `Origin` against `Host`/`X-Forwarded-Host` | Eliminates reverse-proxy default-port `403` edge case |

---

## 3. Complexity vs. Utility Matrix

| Fix Group | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `shell_lexer` precision fixes (git, heredoc, `-c` redirect) | Low (~25 LOC) | Very High (unblocks daily git/here-string commands) | Very Low | **IMPLEMENT** |
| 2. `atomic_io` + `policy` speed & localhost DB fixes | Low (~15 LOC) | High (15× faster file writes, 2× faster secret scans) | Very Low | **IMPLEMENT** |
| 3. `tool.file` mixed-CRLF & paginated `write_file` + `web_http` default-port | Low (~30 LOC) | Medium-High (eliminates subtle workflow friction) | Very Low | **IMPLEMENT** |

---

## 4. Verification Plan

- Write failing Red tests covering all 8 regressions in `test/bb_agent/v172_regression_audit_fixes_test.clj`.
- Add 2 chaos probes (`:shell-lexer-allows-staged-restore-dryrun-clean-and-herestrings`, `:policy-scan-and-file-tools-preserve-speed-and-paginated-writes`) → **112 probes**.
- Re-benchmark `write-atomic-file!` and `policy/scan-secrets` after fixes to verify measured speedup receipts.
