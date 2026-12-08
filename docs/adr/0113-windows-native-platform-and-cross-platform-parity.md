# ADR 0113 — Windows Native Platform Layer & Cross-Platform Parity

- **Status:** Accepted
- **Date:** 2026-12-08
- **Scope:** `src/bb_agent/platform.clj`, `bb.edn`, core shell/path/I/O/goal/security/chaos modules, and cross-platform test suite parity.

## Context

Running Theseus on Windows exposed six systemic POSIX/macOS assumptions:
1. **Pod boot failure:** `bb.edn` hardcoded `org.babashka/go-sqlite3 {:path "../.pods/pod-babashka-go-sqlite3"}`, preventing any `bb` task from starting on Windows.
2. **Hardcoded POSIX shells & signals:** `tool/process.clj`, `hooks.clj`, `recipes.clj`, `plan.clj`, `schedule.clj`, `schedule_probe.clj`, `goal/core.clj`, `goal/observe.clj`, and `goal_bridge.clj` invoked bare `sh`, `bash`, `nohup`, and `kill` subprocesses. On Windows, Git for Windows ships `sh.exe`/`bash.exe` outside `%PATH%`, and `bb` on `%PATH%` is often a `.cmd` shim (`bb.cmd`) that mangles quotes in `bb -e` expressions.
3. **Path-separator security & matching drift:** Backslash paths bypassed `knowledge/tier-of` (`:forbidden`/`:strict` guards), broke `tool/web.clj`, `tool/telegram.clj`, `time_travel.clj`, `repo_map.clj`, `coordinates.clj`, `preflight.clj`, `acp_helpers.clj`, `goal/progress.clj`, `shell_lexer.clj`, `web_data.clj`, and `scripts/check_web_graph.bb`.
4. **NTFS filesystem semantics:** Read-only `.git/objects/*` files caused `fs/delete-tree` to throw `AccessDeniedException`; transient Defender/indexer locks could interrupt `Files/move`; `checkpoints.clj` and `time_travel.clj` did not pass `-c core.autocrlf=false` and only checked `(= canon "/")` for root dirs; `rsi_learn.clj` wrote ISO-8601 filenames containing `:` (illegal on NTFS).
5. **Windows persistence surfaces:** `tool/path.clj` and `shell_lexer.clj` protected `~/.bashrc` and `~/Library/LaunchAgents`, but did not yet protect PowerShell profiles (`Documents/WindowsPowerShell/Microsoft.PowerShell_profile.ps1`, `Documents/PowerShell/Microsoft.PowerShell_profile.ps1`), the Windows Startup folder, `~\` tilde paths, or case-insensitive secret env vars.
6. **Test-suite portability:** Unit, goal, chaos, and E2E suites assumed POSIX `posix-file-permissions`, unprivileged `fs/create-sym-link`, `sqlite3`/`shasum`/`env`/`chmod`/`sleep`/`kill` CLIs, and LF-only CLI stdout.

## Decision

1. **Introduce `src/bb_agent/platform.clj`** (zero new dependencies, < 390 LOC) centralizing:
   - OS detection (`windows?`, `macos?`, `posix?`, `null-device`, `home-dir`).
   - Path & URI normalization (`posix-slashes`, `windows-abs-path?`, `absolute-path-str?`, `file-uri->path`).
   - Shell & native `bb.exe` discovery (`find-posix-shell`, `find-bash`, `find-powershell`, `shell-argv`, `bash-argv`, `current-bb-exe`, `ensure-bb-exe-on-path`, `resolve-cmd-vec`, `spawn-detached!`). Honors `THESEUS_SHELL` override (`powershell`, `pwsh`, `cmd`, `bash`, `sh`, or explicit path); otherwise prefers Git for Windows `sh.exe`/`bash.exe` with PowerShell/`cmd.exe` fallback.
   - Cross-platform process control via Java 9+ `ProcessHandle` (`pid-alive?`, `terminate-pid!`), eliminating `kill` subprocesses.
   - Windows-safe filesystem helpers (`delete-tree-safe!`, `posix-perms-supported?`, `symlinks-supported?`, `shell-runtime-info`).
2. **Switch `bb.edn` `go-sqlite3` pod** from local `:path` to `{:version "0.3.13"}` (already grandfathered; zero new dependencies). Make `test:fast:internal` skip `bb lint` gracefully when `clj-kondo` is absent while keeping `bb lint` fail-closed.
3. **Harden core modules for Windows parity:**
   - Bounded `IOException` retry on `Files/move` in `atomic_io.clj`.
   - Pure `sanitized-shell-env` with case-insensitive secret stripping; `ensure-bb-exe-on-path` applied at subprocess spawn sites (`tool/process.clj`, `hooks.clj`, `recipes.clj`, `platform/spawn-detached!`).
   - `core.hooksPath=NUL` on Windows in `tool/process.clj`; `core.autocrlf=false` and root-dir `fs/parent` check in `checkpoints.clj` and `time_travel.clj`.
   - `posix-slashes` normalization across `knowledge.clj`, `preflight.clj`, `coordinates.clj`, `tool/file.clj`, `repo_map.clj`, `shell_lexer.clj`, `acp_helpers.clj`, `goal_bridge.clj`, `web_data.clj`, and `scripts/check_web_graph.bb`.
   - `absolute-path-str?` across `tool/web.clj`, `tool/telegram.clj`, `time_travel.clj`, and `coordinates.clj`.
   - Windows-safe colon-free digest filenames (`:` -> `-`) in `rsi_learn.clj` when `platform/windows?`.
   - Windows PowerShell profile, Startup folder, and `~\` protection in `tool/path.clj` and `shell_lexer.clj`.

## Consequences

- **Positive:** Theseus boots and runs natively on Windows with zero new dependencies; `bb test:goal` (96/96), `bb test:bb-agent` (850/850), `bb chaos` (160/160), `bb test:fast`, `bb test-roster` (262/262), web module graph, 29/29 Node web tests, and 49/50 E2E suites pass on Windows.
- **Trade-offs:** Symlink-creation tests and POSIX mode-`0600` assertions are gated by `platform/symlinks-supported?` and `platform/posix-perms-supported?` on unprivileged Windows NTFS; enabling Windows Developer Mode re-enables all symlink tests automatically.
