# ADR 0079 — RFC 7231 `Retry-After` Parsing (Delta-Seconds & HTTP-Date) & `browser_read` SSRF Unification (`v1.63.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.63.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent rate-limit & SSRF-hardening standards (Claude Code, Codex CLI, OpenCode, Goose)

## Context

Direct inspection of `src/bb_agent/retry.clj` and `src/bb_agent/browser_tool.clj` surfaced two concrete reliability & security-drift gaps:

1. **Incomplete `Retry-After` Handling (`src/bb_agent/retry.clj`):**
   `retry-after-delay-ms` only read a pre-parsed integer `:retry-after-ms` from `ex-data`. Upstream LLM providers and HTTP gateways frequently emit raw RFC 7231 `Retry-After` headers — either delta-seconds (`"12"`, `"1.5"`) or an RFC 1123 HTTP-date (`"Sun, 06 Dec 2026 08:20:00 GMT"`) — inside `:retry-after` or `:headers {"retry-after" ...}`. Without parsing both RFC 7231 forms against the injected `:clock`, `with-retries` ignored the server's explicit backoff hint and fell back to generic exponential backoff.

2. **Duplicated, Outdated SSRF Regexes & `empty-catch` in `browser_read` (`src/bb_agent/browser_tool.clj`):**
   `browser_tool.clj` maintained its own hand-rolled `private-ip-or-host?` regex table that drifted behind `bb-agent.security/check-url-ssrf` (hardened in ADR 0074 / `v1.58.0`): it still missed decimal IPv4 (`2130706433`), hex IPv4 (`0x7f000001`), octal IPv4 (`0177.0.0.1`), shorthand IPv4 (`127.1`), hex IPv4-mapped IPv6 (`[::ffff:7f00:1]`, `[::ffff:a9fe:a9fe]`), and trailing-dot FQDNs (`localhost.`). In addition, `read-and-close` had two `empty-catch` blocks flagged by `bb anti-slop`.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Claude Code / Codex / OpenCode (2026) | Theseus `v1.62.0` | Theseus `v1.63.0` (Target) |
|---|---|---|---|---|
| `Retry-After` delta-seconds (`"12"`, `"1.5"`) & HTTP-date (`RFC 1123`) parsing | Delta-seconds | Delta-seconds + HTTP-date | `:retry-after-ms` int only | Pure `parse-retry-after-ms` supporting `:retry-after-ms`, `:retry-after`, and `:headers` (delta-seconds + HTTP-date) |
| Single-source-of-truth SSRF check in `browser_read` | Unified | Unified | Duplicated regexes missing decimal/hex/octal/shorthand IPv4 & hex IPv4-mapped IPv6 | Delegates to `bb-agent.security/check-url-ssrf` (URL + DNS-resolved IP) |
| `browser_tool.clj` anti-slop discipline | Clean | Clean | 2 `empty-catch` findings (`40/100`) | `0` findings (`PASS 0/100`) |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Pure `retry/parse-retry-after-ms` (delta-seconds + `DateTimeFormatter/RFC_1123_DATE_TIME`) wired into `with-retries` using injected `:clock` | Low (~30 LOC, zero deps) | High — honors real upstream 429/529 `Retry-After` headers deterministically | Clamped to `[0, 30000]` ms so a rogue header cannot stall a turn indefinitely | **Ship** |
| Replace duplicate `private-ip-or-host?` in `browser_tool.clj` with `security/check-url-ssrf` + clear 2 `empty-catch` blocks | Low (net -15 LOC!) | High — eliminates security-logic duplication and closes bypass drift in `browser_read` | Keeps `.local` mDNS block + DNS-resolved IP check intact | **Ship** |

## Decision

1. Add `bb-agent.retry/parse-retry-after-ms [val now-ms]` supporting numeric/string delta-seconds and RFC 1123 HTTP-dates, clamped to `[0, 30000]` ms, and wire `retry-after-delay-ms` to inspect `:retry-after-ms`, `:retry-after`, and case-insensitive `retry-after` in `:headers` on `(ex-data err)`.
2. Refactor `bb-agent.browser-tool/valid-url?` to delegate URL/scheme/userinfo/IP validation (and DNS-resolved IP validation) directly to `bb-agent.security/check-url-ssrf`, retaining HTTPS-only and `.local` rejection, and replace the two `empty-catch` blocks in `read-and-close` with structured error maps.
3. Add Red/Green TDD tests in `test/bb_agent/v163_retry_after_and_browser_ssrf_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **94 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Net LOC reduction in `browser_tool.clj` with `0/100` anti-slop score.
- Zero overlap with parallel-session WIP files.
