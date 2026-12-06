# ADR 0085 — Web Deck FIFO Active-Session Cap & `429 Retry-After` (`web_auth`, `web`) + `read_file` `:offset`/`:limit` Pagination Parity (`tool.file`) (`v1.69.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.69.0` (106-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & 2026 Harness Research

2026 auth-hardening and long-horizon coding-agent harness audits identified two crisp, high-leverage friction & security gaps in Theseus:

1. **Unbounded Active Sessions & Missing `429 Retry-After` Header (`web_auth.clj`, `web.clj`):**
   - `bb-agent.web-auth` already enforces PBKDF2-SHA256 (`600,000` iterations), constant-time `MessageDigest/isEqual`, and a 5-failure / 60-second login lockout.
   - However, `mint-session!` had no active session cap — repeated logins across devices/scripts could accumulate unbounded entries in `@sessions` and `state/web-sessions.edn` for the full 7-day TTL.
   - Additionally, `bb-agent.web/handle-login` returned `429 {:error "rate-limited" :retry-ms ...}` without the standard RFC 7231 `Retry-After` HTTP header.
2. **Cross-Harness `read_file` `:offset` / `:limit` Friction (`tool/file.clj`):**
   - Frontier models accustomed to Claude Code / OpenCode / OpenCrabs conventions frequently call `read_file` with `{:path ... :offset 100 :limit 50}` instead of `{:start_line 100 :end_line 149}`.
   - Previously, `:offset` and `:limit` were silently ignored, causing `read_file` to dump lines 1..2000 from the top of the file and waste context/turns on long-horizon edits.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | Theseus `v1.68.0` | OpenCrabs / 2026 Hardened Harnesses | Gap |
|---|---|---|---|
| Web Deck concurrent session cap | Unbounded until 7-day TTL | Bounded FIFO cap (evicts oldest sessions automatically) | Add `max-active-sessions` (16) FIFO eviction in `web_auth.clj` |
| `429` login lockout `Retry-After` header | JSON `:retry-ms` only | RFC 7231 `Retry-After: <seconds>` HTTP header + JSON body | Add `Retry-After` header in `web/handle-login` |
| `read_file` `:offset` + `:limit` pagination | Silently ignored (dumps from line 1) | Maps `:offset` (1-based) & `:limit` (count) cleanly to line slice | Support `:offset` & `:limit` in `tool/file.clj` |
| `web_auth.clj` anti-slop hygiene | 6 single-line `empty-catch` blocks | `PASS 0/100` | Document/clean catch blocks in `web_auth.clj` |
| Deterministic chaos coverage | 104 probes | 106+ probes | Add 2 probes → **106 probes** |

### 2.2 Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| FIFO `max-active-sessions` (16) in `web_auth` | Bounds memory and `state/web-sessions.edn` size; automatically revokes oldest abandoned sessions without locking out the user. | 16 concurrent sessions is generous for personal/multi-device use while preventing unbounded growth; `max-active-sessions` is a `def` var so tests/operators can tune it cleanly. |
| `Retry-After` header on `429` login | Standard RFC 7231 signaling for browsers, reverse proxies, and HTTP clients. | Zero breaking change; JSON body `{:error "rate-limited" :retry-ms ...}` is unchanged. |
| `read_file` `:offset` & `:limit` | Eliminates wasted full-file reads when models use Claude Code / OpenCode pagination args; explicit `:start_line`/`:end_line` still take precedence. | Validates `:offset >= 1` and `:limit >= 1` explicitly so invalid inputs fail clearly instead of silently mis-slicing. |

### 2.3 Complexity vs. Utility Matrix

| Option | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `web_auth` FIFO session cap + `429 Retry-After` + anti-slop cleanup | Low (~25 LOC) | High (bounded auth state + RFC 7231 compliance) | Very Low | **IMPLEMENT** |
| 2. `read_file` `:offset`/`:limit` support | Trivial (~12 LOC) | High (eliminates cross-harness pagination friction) | Very Low | **IMPLEMENT** |
| 3. Distributed Redis session store | High (new daemon + deps) | Low | High | **REJECT** (violates Rule 19) |

---

## 3. Decision & Architecture

1. **`src/bb_agent/web_auth.clj` & `src/bb_agent/web.clj`:**
   - Add `(def max-active-sessions 16)` and `cap-sessions` (pure FIFO eviction keeping the `max-active-sessions` entries with highest `:expires`) applied in `mint-session!`.
   - In `web/handle-login`, attach `"Retry-After"` (ceiling seconds, `>= 1`) to the `429` response headers.
   - Clean up the 6 single-line `empty-catch` blocks in `web_auth.clj` so `bb anti-slop` reports `PASS 0/100`.
2. **`src/bb_agent/tool/file.clj`:**
   - In `read-file!`, accept `:offset` (when `:start_line` is nil) and `:limit` (when `:end_line` is nil, computing `end_line = (+ (or start_line 1) limit - 1)`), validating both as positive integers (`>= 1`).
3. **106-Probe Chaos Suite:**
   - Add `:web-auth-fifo-session-cap-and-429-retry-after` and `:read-file-honors-offset-and-limit-pagination` to `src/bb_agent/chaos_probes_hardening.clj` (total **106** probes) and update `test/bb_agent/chaos_certification_test.clj`.
