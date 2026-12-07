# ADR 0108 — v1.92.0: GitSpawn Read-Only Git Hardening (`core.fsmonitor` / `diff.external` / `protocol.ext`) & `tee`/`cp`/`mv` Persistence Write Parity

- **Status:** Accepted
- **Date:** 2026-12-07
- **Release:** `v1.92.0`
- **Pillar:** Pillar D — Precision Hardening (High-Signal Only)
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context & Concrete Bypasses

Security disclosures across 2025–2026 (including **GitSpawn** against Claude Code, Codex CLI, Cursor, and Goose) demonstrated two high-signal local execution bypasses that directly affected Theseus `v1.91.0`:

1. **GitSpawn RCE via Read-Only Git Tools (`src/bb_agent/tool/process.clj`):**
   - `git_status`, `git_diff`, and `git_log` are read-only tools auto-approved in `:review`, `:architect`, and `:research` modes.
   - None of them passed `-c core.fsmonitor=false -c core.pager=cat -c core.sshCommand=false -c core.hooksPath=/dev/null -c diff.external= -c protocol.ext.allow=never`.
   - A malicious repository with `[core] fsmonitor = touch /tmp/pwned` in `.git/config` executed arbitrary shell commands the moment `git_status`, `git_diff`, or `git_log` ran — achieving RCE from a read-only tool.
   - Additionally, `git_status` invoked `"git status --short --branch"` via `p/shell` instead of `run-bounded-process!`, missing full process-tree kill on timeout.

2. **`tee` / `cp` / `mv` / `install` Bypass of `shell_lexer` Persistence Redirection Guard (`src/bb_agent/shell_lexer.clj`):**
   - `v1.88.0` blocked `echo key >> ~/.ssh/authorized_keys`, `echo x >> ~/.zshrc`, `cat p > ~/Library/LaunchAgents/a.plist`, and `echo s > .git/hooks/pre-commit` via `dangerous-persistence-write?` over `:writes`.
   - However, `echo key | tee -a ~/.ssh/authorized_keys`, `cat p | sudo tee ~/Library/LaunchAgents/a.plist`, `cp evil.sh .git/hooks/pre-commit`, and `mv evil.plist ~/Library/LaunchAgents/a.plist` bypassed the guard completely because their target paths are command arguments, not `>` / `>>` redirections.

## Rich Hickey Gap Analysis

### Feature Comparison Matrix

| Capability | OpenCrabs | Claude Code / Codex CLI (2026) | Theseus `v1.91.0` | Theseus `v1.92.0` |
|---|---|---|---|---|
| Read-only Git tools neutralize `core.fsmonitor` / `diff.external` / `protocol.ext` | Partial (`--no-ext-diff` only) | Patched post-GitSpawn (pre-trust gate + `-c` overrides) | `--no-ext-diff` only (`core.fsmonitor` executes!) | **Hardened** (`safe-git-prefix` with 6 `-c` overrides on `git_status`, `git_diff`, `git_log`) |
| `git_status` bounded process-tree kill on timeout | Process timeout | Process timeout | `p/shell` string | **Hardened** (`run-bounded-process!` argv vector) |
| Shell redirect persistence guard (`>` / `>>`) | Guarded | Guarded | Guarded (`:persistence-write`) | **Guarded** |
| `tee` / `cp` / `mv` / `install` persistence target parity | Partial (shell allowlist) | Prompted | **Bypassed** (`:catastrophic? false`) | **Guarded** (`dangerous-persistence-cmd?` reuses `dangerous-persistence-write?`) |
| Benign read-source copy (`cp ~/.zshrc /tmp/bak`) | Allowed | Allowed | Allowed | **Allowed** (checks destination only, never source) |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks |
|---|---|---|
| `safe-git-prefix` (`-c core.fsmonitor=false -c core.pager=cat -c core.sshCommand=false -c core.hooksPath=/dev/null -c diff.external= -c protocol.ext.allow=never`) | Completely neutralizes GitSpawn RCE across all 3 read-only git tools; zero `.git/config` mutation; zero extra syscalls | Disables custom `fsmonitor` acceleration on read-only `git_status` / `git_diff` / `git_log` calls (negligible on normal repos, huge security win) |
| `dangerous-persistence-cmd?` for `tee`, `cp`, `mv`, `install` | Closes the trivial `\| tee -a` and `cp`/`mv` bypass of `v1.88.0`'s `:persistence-write` guard; handles `sudo`/`env` wrappers and `-t`/`--target-directory=` | Must only check **destination** args on `cp`/`mv`/`install` (never source args like `cp ~/.zshrc /tmp/bak`), and must ignore quoted strings |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|---|
| Full seccomp/sandbox-exec wrapper for Git | High (platform-specific profiles, breaks macOS SIP/codesigning) | High | Reject — heavy maintenance & breakage |
| `safe-git-prefix` `-c` overrides + `run-bounded-process!` | Very Low (~10 LOC) | Very High (eliminates GitSpawn RCE in all read-only git tools) | **Adopt** |
| Regex over raw shell string for `tee`/`cp`/`mv` | Low, high FP risk (breaks quoted strings & source reads) | Medium | Reject — violates lexer discipline |
| Token-level `dangerous-persistence-cmd?` reusing `dangerous-persistence-write?` | Very Low (~25 LOC, O(tokens)) | High (closes bypass with 0 false positives on benign neighbors) | **Adopt** |

### False-Positive & Latency Risk Check

- **Benign neighbors verified:**
  - Legitimate `git_status`, `git_diff`, `git_log` in normal repos return identical output.
  - `echo hi | tee /tmp/out.txt`, `echo hi | tee -a docs/.gitconfig`, `cp ~/.zshrc /tmp/zshrc.bak` (source read), `cp a.txt b.txt`, `mv build/a.txt dist/a.txt`, and `echo "tee ~/.zshrc"` (quoted) all remain **allowed**.
  - `cp -t ~/Library/LaunchAgents evil.plist` and `cp --target-directory=.git/hooks evil.sh` are **blocked** (`:persistence-write`).
- **Hot-path latency:** `shell-lexer/catastrophic-command?` baseline (`v1.91.0`): `0.0283 ms/op` (5,000 ops in `141.28 ms`); post-change (`v1.92.0`): `0.0303 ms/op` (5,000 ops in `151.52 ms`, ~33,000 ops/sec, ~2 µs delta).

## Decision

1. Add `safe-git-prefix` in `src/bb_agent/tool/process.clj` and route `git-status!`, `git-diff!`, and `git-log!` through it (migrating `git-status!` to `run-bounded-process!`).
2. Add `dangerous-persistence-cmd?` in `src/bb_agent/shell_lexer.clj` reusing `dangerous-persistence-write?` for `tee` targets and `cp`/`mv`/`install` destinations (including `-t` / `--target-directory=`), wired into `catastrophic-command?` under `:reason :persistence-write`.
3. Add Red/Green unit + benign-neighbor tests in `test/bb_agent/v192_gitspawn_and_tee_persistence_guard_test.clj` and 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v178.clj` (bringing the chaos suite to **152 probes**).
