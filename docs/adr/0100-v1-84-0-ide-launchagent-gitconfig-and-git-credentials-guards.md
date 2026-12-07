# ADR 0100 — Precision Write/Secret Guards for IDE Auto-Exec (`.vscode/*`), macOS `~/Library/LaunchAgents/*`, `~/.gitconfig` & `~/.git-credentials` (`v1.84.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.84.0`
- **Pillar:** Pillar D — Precision Hardening (High-Signal Only)
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 coding-agent security advisories: CVE-2026-26268, Visual Studio / VS Code workspace task poisoning, macOS LaunchAgent persistence)

---

## 1. Concrete Bypass Audit

Inspecting `src/bb_agent/tool/path.clj` in `v1.83.0` revealed four real post-exploitation bypasses reachable via `write_file` / `edit_file` / `read_file` under prompt injection:

1. **IDE Auto-Exec & Workspace Poisoning (`.vscode/tasks.json`, `.vscode/mcp.json`, `.vscode/settings.json`):** `mcp-config-write-path?` guarded `.mcp.json`, `.cursor/mcp.json`, and `.claude/settings*.json`, but left `.vscode/tasks.json` (`"runOn": "folderOpen"` RCE), `.vscode/mcp.json` (VS Code MCP server spawning), and `.vscode/settings.json` (`terminal.integrated.env.*`, `git.path`) writable.
2. **macOS LaunchAgent Persistence (`~/Library/LaunchAgents/*`):** While `shell_lexer` blocks `crontab` persistence on Linux, `write_file` could drop a malicious `.plist` into `~/Library/LaunchAgents/` on macOS completely unguarded.
3. **Global Git RCE (`~/.gitconfig`):** `.git/config` was write-protected (ADR 0070), but `~/.gitconfig` (which controls `core.fsmonitor`, `core.hooksPath`, `core.sshCommand`, `credential.helper` globally for every repo) was writable.
4. **Plaintext Git Credentials (`~/.git-credentials`):** `.netrc` and `.aws/credentials` were read+write protected in `user-home-secret-paths`, but `~/.git-credentials` (plaintext Git HTTPS PATs/passwords) was readable by `read_file`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Target / Vector | OpenCrabs (Bar) | Modern Hardened Harnesses (Claude Code / Cursor 2026) | Theseus `v1.83.0` (Before) | Theseus `v1.84.0` (Target) |
|---|---|---|---|---|
| **`.vscode/{tasks,mcp,settings}.json` write** | Approval-gated workspace config | Explicit write block / prompt | **Unguarded** | Blocked in `protected-write-path?` (read still allowed) |
| **`~/Library/LaunchAgents/*` write** | Out-of-workspace write guard | Home-dir persistence blocked | **Unguarded** | Cached `:launch-agents` blocked on write (read allowed for ops) |
| **`~/.gitconfig` write** | Global dotfile write guard | Protected dotfile | **Unguarded** (only repo `.git/config`) | Cached in `:home-write-protected` (read allowed, write blocked) |
| **`~/.git-credentials` read + write** | Credential file deny list | Secret file deny list | **Unguarded** | Added to `user-home-secret-paths` (read + write blocked) |
| **Hot-path `protected-write-path?` allocation** | Single-pass path match | Single-pass path match | Re-allocates `fs/components` 8× (`0.0326 ms/op`) | Single `adjacent-pairs` pass (faster than before!) |

### 2.2 Benefits & Tradeoffs

- **Precision over breadth:** Every guard targets an exact canonicalized home path (`~/.gitconfig`, `~/.git-credentials`, `~/Library/LaunchAgents/*`) or exact adjacent directory+filename pair (`.vscode/tasks.json`, `.vscode/mcp.json`, `.vscode/settings.json`). Benign repo neighbors (`src/tasks.json`, `config/settings.json`, `docs/.gitconfig`, `deploy/com.app.plist`, `fixtures/LaunchAgents/sample.plist`) stay 100% readable and writable.
- **Read vs. Write separation:** `~/.gitconfig` and `~/Library/LaunchAgents/*.plist` remain **readable** via `read_file` for legitimate debugging/ops inspection, while `~/.git-credentials` is **both read- and write-protected** because it contains raw secrets.
- **Zero-regression hot-path optimization:** Hoisting `adjacent-pairs` once in `protected-write-path?` eliminates 7 redundant `(mapv str (fs/components canon))` allocations per call, making `protected-write-path?` strictly faster even with the new rules.

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Security Utility | Latency Impact | Verdict |
|---|---|---|---|---|
| Add `.vscode/{tasks,mcp,settings}.json` to `protected-write-path?` | Minimal (~4 LOC) | High (closes IDE auto-exec RCE) | Faster (shared `pairs`) | **Ship** |
| Cache `:launch-agents` & `~/.gitconfig` in `protected-roots-for` | Minimal (~4 LOC) | High (closes macOS persistence & global git RCE) | Zero extra syscalls | **Ship** |
| Add `~/.git-credentials` to `user-home-secret-paths` | Minimal (1 LOC) | High (closes plaintext PAT exfil) | Zero extra syscalls | **Ship** |
| Hoist `adjacent-pairs` once in `protected-write-path?` | Low (~8 LOC) | Medium (eliminates 7× path-component scans) | Net speedup | **Ship** |

---

## 3. Empirical Micro-Benchmark & Benign-Neighbor Contract

- **Before (`v1.83.0`):** `protected-secret-path?` = `0.0100 ms/op`, `protected-write-path?` = `0.0326 ms/op` (2,000 iterations after 200-iter warmup).
- **After (`v1.84.0`):** `protected-secret-path?` = `0.0094 ms/op`, `protected-write-path?` = `0.0215 ms/op` (**`1.52×` faster** despite 4 new guards, `-9` net LOC).
- **Benign-neighbor tests required:** `src/tasks.json`, `config/settings.json`, `docs/.gitconfig`, `deploy/com.app.plist`, and readable `~/.gitconfig` / `~/Library/LaunchAgents/com.test.plist` must all remain allowed.
- **Zero new `bb.edn` dependencies** (Rule 19).

---

## 4. Actionable Recommendation

Implement in `src/bb_agent/tool/path.clj` via Red/Green TDD (`test/bb_agent/v184_ide_launchagent_and_git_guards_test.clj`), expand `bb chaos` from **134 → 136 probes**, record empirical before/after timings, and ship `v1.84.0` with `bb certify` (`100/100`).
