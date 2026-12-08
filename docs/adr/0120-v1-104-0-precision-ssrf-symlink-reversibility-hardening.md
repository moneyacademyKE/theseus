# ADR 0120: `v1.104.0` — Precision Hardening: Multi-Record DNS SSRF, Dangling-Symlink Workspace Jail, and Lexer-Backed Reversibility Classification

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.104.0` (Pillar D — Precision Hardening, High-Signal Only)
- **Benchmark Bar:** OpenCrabs (plus Claude Code / Codex CLI / OpenCode 2025–2026 security findings; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

## Context

Under our 4-pillar rotation (`v1.100.0` Pillar A → `v1.101.0`/`v1.102.0` Pillar B → `v1.103.0` Pillar C → `v1.104.0` Pillar D), Pillar D mandates **precision hardening only when backed by a concrete, reproducible bypass**, paired with **benign-neighbor false-positive tests** and **zero hot-path latency regression**.

A direct audit of Theseus's live security seams (`security.clj`, `browser_tool.clj`, `a2a_tool.clj`, `policy.clj`, `approval.clj`, `shell_lexer.clj`) surfaced three concrete gaps:

1. **Multi-Record DNS / Hostname SSRF Bypass (`browser_tool.clj`, `a2a_tool.clj`):**
   - `browser_tool.clj:20` resolved only a single DNS record via `InetAddress/getByName`, so a multi-homed hostname returning `[93.184.216.34, 169.254.169.254]` bypassed the check; it also caught `Throwable` and returned `true` (fail-open).
   - `a2a_tool.clj:89` ran only zero-DNS lexical `security/check-url-ssrf` on non-localhost URLs, allowing DNS-resolving aliases like `http://169.254.169.254.nip.io:8080/` or `http://localtest.me:8080/` to bypass SSRF and hit cloud metadata or loopback services.
2. **Dangling-Symlink Workspace Jail Escape (`policy/check-workspace-jail`):**
   - `policy/canonicalize-nonexistent` checked `(fs/exists? p-obj {:nofollow-links false})` and walked up ancestors without checking `(fs/sym-link? cur)`. A dangling symlink inside the workspace (`workspace/escape -> /etc/new-file` or `workspace/dir-link -> /tmp/outside-newdir`) returned `{:confined? true}`, allowing a write to escape the workspace jail on creation.
3. **Regex Reversibility Classification Bypass & Quoted-String False Positives (`approval/classify-reversibility`):**
   - `irreversible-shell-re` missed flag-interleaved invocations (`git -C /repo push origin main`, `terraform -chdir=infra apply`) and unclosed shell syntax.
   - Simultaneously, it produced false positives on benign neighbors (`echo "rm -rf /tmp/foo"`, `git commit -m "fix deploy"`, `rg "drop table" src/`, `git push --dry-run`, `git push -n`).

## Rich Hickey Gap Analysis

### Feature Comparison vs Reference Harnesses

| Capability | OpenCrabs (Bar) | Claude Code / Codex CLI (2025–2026) | Theseus `v1.103.0` | Theseus `v1.104.0` (Target) |
|---|---|---|---|---|
| **Multi-record DNS SSRF check (`getAllByName`)** | Explicit DNS resolution + IP blocklist across A/AAAA records | Host/sandbox network egress policies | `browser_tool` checked only 1st `getByName` record; `a2a_tool` did zero DNS resolution | Unified `security/check-url-ssrf-resolved` checking **every** `getAllByName` IP + `.local`/`.internal` block, wired into `browser_tool` & `a2a_tool` |
| **Dangling-symlink workspace jail confinement** | Canonicalization + boundary check before read/write | Patched canonical path & workspace escape (CVE-2025-59532) | `tool/path.clj` handled dangling symlinks, but `policy/check-workspace-jail` did not | Bounded 16-hop dangling & intermediate symlink resolution in `policy/canonicalize-nonexistent` with fail-closed cycle guard |
| **Shell reversibility classification** | Command-level approval with argument awareness | Pre-tool AST/policy hooks | Raw regex `irreversible-shell-re` (bypassed by `git -C ... push`, false-positives on quoted strings & `--dry-run`) | Sound substring prefilter + `shell-lexer/irreversible-command?` (unwraps wrappers, skips quoted args & `--dry-run`/`-n`, fails closed on unclosed syntax) |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| `security/check-url-ssrf-resolved` | Closes split-record DNS & `nip.io`/`localtest.me` SSRF on both `browser_tool` and `a2a_tool` with injectable `resolve-fn` for deterministic offline testing. | Offline sandboxes throw `UnknownHostException` on real hostnames. | Default `:fail-closed-on-dns-error? false` preserves offline testability while failing closed on any resolved private/metadata/loopback IP (and rejecting `.local`/`.internal` lexically); callers needing strict DNS-required mode can pass `:fail-closed-on-dns-error? true`. |
| Dangling-symlink `policy/canonicalize-nonexistent` | Closes real workspace-jail escape for both leaf and intermediate dangling symlinks; eliminates symlink-cycle hangs. | Extra `fs/sym-link?` check during ancestor walk for non-existent paths. | Only executes on non-existent targets (existing files take the fast `fs/canonicalize` path); bounded at 16 hops. |
| Lexer-backed `approval/classify-reversibility` | Eliminates quoted-string & `--dry-run` false positives while catching `git -C ... push`, `terraform -chdir=... apply`, and unclosed syntax. | Lexing every shell command could add overhead on simple benign commands. | Sound lowercase literal prefilter skips `shell-lexer/lex` when no irreversible anchor or quote/heredoc delimiter appears, keeping benign commands at ~`1.5 µs/op`. |

### Complexity vs Utility Matrix

| Improvement | Complexity (1–5) | Utility / Risk Reduction (1–5) | False-Positive Risk | Latency Impact | Verdict |
|---|---|---|---|---|---|
| Multi-record DNS SSRF (`check-url-ssrf-resolved`) | 2 | 5 | Very Low (explicit `127.0.0.1` localhost A2A bridge preserved) | Zero on lexical path; 1 `getAllByName` on network tool calls | **Ship** |
| Dangling-symlink jail fix (`policy/check-workspace-jail`) | 2 | 5 | None (in-workspace relative symlinks still `:confined? true`) | Zero on existing files; negligible on nonexistent | **Ship** |
| Lexer-backed `approval/classify-reversibility` | 2 | 5 | **Reduces** false positives (fixes quoted & `--dry-run` FPs) | Zero regression via sound prefilter | **Ship** |

### False-Positive & Latency Risk Check

- **Benign-neighbor coverage required in TDD:**
  - Multi-record public DNS (`["93.184.216.34" "2606:2800:220:1:248:1893:25c8:1946"]`) → allowed.
  - Explicit localhost `a2a_task` (`http://127.0.0.1:8080`) → allowed (OpenCrabs local bridge).
  - In-workspace dangling relative symlink (`ws/link -> sub/future.txt`) → `:confined? true`.
  - Quoted & dry-run shell commands (`echo "rm -rf /tmp/foo"`, `git commit -m "fix deploy"`, `rg "drop table" src/`, `git push --dry-run`, `git push -n`) → `:costly-reversible` (NOT `:irreversible`).
- **Before micro-benchmarks (baseline `v1.103.0`):**
  - `security/check-url-ssrf`: `3.02 µs/op`
  - `policy/check-workspace-jail`: `26.66 µs/op`
  - `approval/classify-reversibility` (benign `git status && rg foo src/`): `1.57 µs/op`

## Decision

Implement all three precision-hardening fixes in `v1.104.0` with zero new dependencies, full Red/Green TDD + benign-neighbor suites (`test/bb_agent/v1104_precision_hardening_test.clj`), and 2 new deterministic chaos probes in `chaos_probes_v196.clj` (bringing `bb chaos` to **176 probes**).
