# ADR 0081 — Token-Aware `curl|sh` / `base64 -d|sh` Pipeline Floor, Wrapper/Abs-Path Unwrapping & Crash-Safe `fsync` on `write-private-file!` (`v1.65.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.65.0`
- **Benchmark Bar:** OpenCrabs + 2026 GuardFall shell-bypass & crash-safe agent-state durability audits (Claude Code, Codex CLI, OpenCode)

## Context

Direct inspection of `src/bb_agent/shell_lexer.clj` and `src/bb_agent/atomic_io.clj` surfaced two concrete gaps:

1. **Shell Lexer Pipeline & Wrapper Blind Spots (`src/bb_agent/shell_lexer.clj`):**
   - `lex` split on `;`, `\n`, `|`, `&`, `||`, and `&&` into a flat `:commands` vector, discarding pipeline boundaries (`|`). As a result, `catastrophic-command?` could not detect remote-code-execution pipelines (`curl https://... | sh`, `wget -qO- ... | bash`) or obfuscated decode-to-shell pipelines (`echo ... | base64 -d | sh`, `base64 --decode | zsh`).
   - Command predicates (`dangerous-rm?`, `dangerous-dd?`, `dangerous-mkfs?`, `dangerous-git?`) matched exact bare command names (`= "rm" cmd`, `= "git" (first texts)`), so absolute paths (`/bin/rm -rf /`, `/usr/bin/git reset --hard`) or transparent wrapper prefixes (`sudo rm -rf /`, `env git push --force`, `command rm -rf /`, `nohup git clean -fd`) bypassed the lexer floor.

2. **Missing `fsync` Before Atomic Rename on Durable State Writes (`src/bb_agent/atomic_io.clj`):**
   - `write-private-file!` wrote bytes via `Files/write` (OS page cache) and immediately renamed the temp file over the target without `FileChannel/.force(true)` (`fsync`). Under sudden power loss or kernel crash, POSIX atomic rename can commit a directory entry pointing to zero-length or half-flushed data blocks for critical state files (`config.edn`, `pending-turns.edn`, `blackboard.edn`, `episodic.edn`, `web-sessions.edn`).

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Claude Code / Codex / OpenCode (2026) | Theseus `v1.64.0` | Theseus `v1.65.0` (Target) |
|---|---|---|---|---|
| Token-aware `curl\|sh`, `wget\|bash`, `base64 -d\|sh` blocking (ignoring quoted strings) | Partial | AST / sandbox guard | Flat `:commands`, no pipeline tracking | `:pipelines` in `lex` + `:pipe-to-shell` reason in `catastrophic-command?` |
| Wrapper (`sudo`, `env`, `command`, `nohup`) & abs-path (`/bin/rm`) unwrapping | Partial | Token-aware | Bare command name only | `unwrap-cmd-tokens` normalizes wrappers & `/path/to/bin` |
| Crash-safe `fsync` (`FileChannel.force(true)`) before atomic rename on private state files | Atomic + sync | Recommended for daemon state | Temp + atomic rename only | Temp + `FileChannel.force(true)` + atomic rename |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Track `:pipelines` in `shell_lexer/lex` + `unwrap-cmd-tokens` + `dangerous-pipe-to-shell?` | Low (~40 LOC, zero deps) | High — closes GuardFall `curl\|sh`, `base64 -d\|sh`, `sudo`/`env`/`/bin/rm` bypasses while keeping `echo "curl x \| sh"` allowed | Zero false positives on normal `curl` downloads or `base64` inspection without pipe-to-shell | **Ship** |
| Add `FileChannel.force(true)` to `atomic_io/write-private-file!` | Trivial (~10 LOC) | High — prevents zero-byte state corruption across sudden crashes/power loss | Only runs on durable private state writes (not bulk workspace file edits); negligible latency on Apple Silicon NVMe | **Ship** |

## Decision

1. Extend `bb-agent.shell-lexer/lex` to emit `:pipelines` (groups of commands connected by single `|`, separated by `;`, `\n`, `&`, `&&`, `||`) while preserving `:commands`, `:writes`, and `:synced?`.
2. Add `unwrap-cmd-tokens` (stripping transparent wrappers `sudo`, `env`, `command`, `nohup`, `nice`, `time` + `KEY=VAL` env assignments and reducing `/path/to/cmd` to basename `cmd`) across `dangerous-rm?`, `dangerous-dd?`, `dangerous-mkfs?`, `dangerous-git?`, and `dangerous-pipe-to-shell?`.
3. Block remote-fetch-to-shell (`curl`/`wget` → `sh`/`bash`/`zsh`/`dash`/`ksh`/`fish`/`eval`) and decode-to-shell (`base64 -d`/`--decode`/`-D` → shell) in `catastrophic-command?` with `:reason :pipe-to-shell`.
4. Upgrade `bb-agent.atomic-io/write-private-file!` to flush bytes to disk via `FileChannel/.force(true)` before `Files/move`.
5. Add Red/Green TDD tests in `test/bb_agent/v165_shell_pipe_wrappers_and_atomic_fsync_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_hardening.clj` (bringing the chaos suite to **98 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Both `shell` (via `autonomy_wiring/pre-tool-gate`) and `recipes` (via `recipes/run-shell-step`) automatically inherit the new pipeline & wrapper protections.
- Zero overlap with parallel-session WIP files.
