# ADR 0074 — SSRF IPv4-Mapped IPv6 / Non-Standard IPv4 Hardening, Multi-Level Symlink Ancestor Canonicalization & `browser_cli` Security Parity (`v1.58.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.58.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent security audits (Claude Code CVEs 2025-59829 / 2026-25724 / 2026-39861, Codex CLI, OpenCode, Goose, Brig microVM symlink-escape disclosures)

## Context

2026 harness security disclosures highlight three recurring infrastructure-layer bypasses that defeat string-level guardrails in autonomous coding agents:

1. **SSRF Host-Encoding Bypasses (`src/bb_agent/security.clj`):**
   Theseus's zero-DNS `check-url-ssrf` (introduced in ADR 0057) blocked plain dotted-quad RFC 1918, `127.*`, `169.254.*`, `localhost`, `::1`, `fe80:`, and `fd00:`, leaving five classic zero-DNS bypasses open:
   - **IPv4-mapped & expanded IPv6:** `http://[::ffff:127.0.0.1]/`, `http://[::ffff:169.254.169.254]/`, `http://[::ffff:10.0.0.1]/`, `http://[::ffff:7f00:1]/`, `http://[0:0:0:0:0:0:0:1]/`, `http://[::]/`.
   - **Incomplete IPv6 private/link-local ranges:** `fc00::/7` only matched `fd00:`, missing `fc00:`–`fdff:` (e.g. `fc00::1`, `fd12::1`) and `fe80::/10` (`fe80:`–`febf:`).
   - **Carrier-Grade NAT (`100.64.0.0/10`):** Alibaba Cloud metadata (`100.100.100.200`) and Tailscale internal networks (`100.64.*`–`100.127.*`).
   - **Non-standard IPv4 notations:** decimal (`http://2130706433/`), hex (`http://0x7f000001/`), octal (`http://0177.0.0.1/`), and shorthand (`http://127.1/`, `http://10.1/`, `http://0/`).
   - **Userinfo smuggling & trailing FQDN dots:** `http://example.com@169.254.169.254/`, `http://localhost./`, `http://metadata.google.internal./`.

2. **Multi-Level Non-Existent Ancestor Symlink Escape (`src/bb_agent/tool/path.clj`):**
   `safe-canonical` canonicalized `target` if it existed, or `(fs/parent abs)` if the immediate parent existed, and otherwise fell back to raw `(fs/absolutize target)`. If a workspace contained a symlink `link -> /repo/.git` (or `link -> ~/.ssh`), writing to `link/hooks/new-subdir/pre-commit` had a non-existent immediate parent `link/hooks/new-subdir`, so `safe-canonical` skipped symlink resolution completely and `protected-write-path?` returned `false` — allowing `write_file` (`fs/create-dirs`) to write straight through the symlink into `.git/hooks/` or `~/.ssh/`.

3. **`browser_cli` Security-Seam Parity Gap (`src/bb_agent/security.clj` + `src/bb_agent/autonomy_wiring.clj`):**
   While `browser_cli` gained SSRF gating (ADR 0058) and circuit-breaker guarding (ADR 0073), it was still absent from `security/source-tools`, `security/external-source-tools`, `security/outbound-tools`, `security/exfil-risk`, `autonomy-wiring/firewall-tools`, and `autonomy-wiring/output-scrub-tools`. Consequently, `browser_cli` outputs bypassed prompt-injection taint tracking, `<untrusted_tool_output>` envelope framing, invisible-Unicode stripping, secret firewalling, and outbound URL exfiltration checks.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Claude Code / Codex / OpenCode (2026) | Theseus `v1.57.0` | Theseus `v1.58.0` (Target) |
|---|---|---|---|---|
| Zero-DNS SSRF: IPv4-mapped IPv6 (`::ffff:*`, `::`, `fc00::/7`, `fe80::/10`) | Partial | Varies by runtime | Only `::1`, `fe80:`, `fd00:` | Full pure-data IPv6 + IPv4-mapped IPv6 classification |
| Zero-DNS SSRF: Decimal / Hex / Octal / Shorthand IPv4 & CGNAT (`100.64.0.0/10`) | Partial | Often relies on OS resolver | Dotted-quad only | Full pure-data `parse-ipv4-octets` + CGNAT `100.64.0.0/10` |
| Zero-DNS SSRF: URL Userinfo & Trailing-Dot FQDN (`localhost.`) | Partial | Rejects userinfo in browser tools | `browser_read` only, not `check-url-ssrf` | Blocked uniformly in `check-url-ssrf` |
| Multi-level non-existent path symlink canonicalization | Single-parent or OS sandbox | OS sandbox / `realpath` ancestor walk | 1-level parent only | Recursive nearest-existing-ancestor canonicalization |
| `browser_cli` taint / Unicode sanitization / secret-firewall / exfil parity | N/A | Unified browser tool | `browser_read` only | Full parity across `security.clj` + `autonomy_wiring.clj` |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Pure-data IPv4/IPv6 + userinfo + CGNAT + trailing-dot hardening in `security/check-url-ssrf` | Low (~65 LOC, zero DNS, zero deps) | High — closes 5 real SSRF bypass classes across `browser_read`, `browser_cli`, `a2a_task` | Zero network I/O latency; `allow-localhost?` preserved for `a2a_task` | **Ship** |
| Nearest-existing-ancestor symlink walk in `tool.path/safe-canonical` | Very Low (~15 LOC) | High — closes arbitrary-depth symlink escape on `protected-write-path?` & `protected-secret-path?` | Pure local `fs/exists?` walk up to filesystem root; O(depth) | **Ship** |
| Add `"browser_cli"` to `security.clj` sets/exfil + `autonomy_wiring.clj` firewall/scrub sets | Very Low (~10 LOC) | High — eliminates asymmetric trust gap between `browser_read` and `browser_cli` | `browser_cli` outputs now get `<untrusted_tool_output>` wrapping & secret redaction | **Ship** |
| Live DNS resolution inside `check-url-ssrf` | High (blocking network I/O, DNS rebinding race, test flakiness) | Medium | Violates deterministic zero-DNS contract & breaks offline tests | **Defer** |

## Decision

1. Harden `bb-agent.security/check-url-ssrf` with pure, deterministic, zero-DNS parsers for:
   - URL userinfo rejection (`:userinfo-not-allowed`),
   - trailing-dot FQDN normalization (`localhost.`, `metadata.google.internal.`),
   - standard and non-standard IPv4 notations (decimal, hex `0x...`, octal `0...`, shorthand `127.1` / `10.1` / `0`),
   - Carrier-Grade NAT (`100.64.0.0/10`, including `100.100.100.200`),
   - IPv6 unspecified (`::`, `0:0:0:0:0:0:0:0`), expanded loopback (`0:0:0:0:0:0:0:1`), Unique Local (`fc00::/7`), link-local (`fe80::/10`), and IPv4-mapped IPv6 (`::ffff:a.b.c.d` and `::ffff:xxxx:yyyy`).
2. Upgrade `bb-agent.tool.path/safe-canonical` to walk up the ancestor chain to the nearest existing directory, canonicalize it with `fs/canonicalize`, and re-append the non-existent relative tail.
3. Add `"browser_cli"` to `bb-agent.security/{source-tools,external-source-tools,outbound-tools,exfil-risk}` and `bb-agent.autonomy-wiring/{firewall-tools,output-scrub-tools}`.
4. Add Red/Green unit tests in `test/bb_agent/v158_ssrf_symlink_and_browser_cli_security_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **84 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Zero live DNS calls or test flakiness.
- All three fixes compose cleanly into existing execution seams (`autonomy_wiring/pre-tool-gate`, `autonomy_wiring/post-tool-pipeline`, `tool/path/protected-write-path?`, `tool/path/protected-secret-path?`, `security/note-exposure`, `security/taint-gate-decision`) with zero dead vars or parallel-session file collisions.
