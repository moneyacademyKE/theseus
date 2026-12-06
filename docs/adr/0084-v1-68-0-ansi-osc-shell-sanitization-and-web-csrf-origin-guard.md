# ADR 0084 — Unconditional Shell ANSI CSI/OSC/Control-Char Sanitization (`aci`, `autonomy_wiring`) & Web Deck Cross-Site `Origin`/`Sec-Fetch-Site` CSRF Guard (`web_http`, `web`) (`v1.68.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.68.0` (104-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & 2026 Harness Research

2026 security audits of CLI/Web coding-agent harnesses (Trail of Bits, Practical DevSecOps, Rafter, MCPSec) highlighted two concrete defense-in-depth gaps in Theseus:

1. **ANSI Escape Sequence Injection (AESI) on Short Shell Outputs:**
   - `bb-agent.aci/strip-ansi` only stripped ANSI CSI (`\x1b[...]`) sequences, leaving ANSI OSC sequences (`\x1b]...\x07` / `\x1b]...\x1b\\` — used for OSC-52 clipboard exfiltration, OSC-8 spoofed hyperlinks, and terminal title hijacking) and C0 control bytes (`\x00–\x08`, `\x0b`, `\x0c`, `\x0e–\x1f`, `\x7f`) intact.
   - Worse, `autonomy_wiring/post-tool-pipeline` only invoked `aci/compress-tool-output` (and thus `strip-ansi`) when shell output exceeded `4000` chars (`:aci/threshold`). Short shell outputs (`< 4000` chars — the vast majority of commands) passed raw ANSI CSI/OSC/C0 bytes straight into the LLM context and display surfaces.
2. **Web Deck Cross-Origin Mutation (`Origin` / `Sec-Fetch-Site`) CSRF Guard:**
   - Although the Web Deck uses `Authorization: Bearer` tokens and `X-Frame-Options: DENY` + HTTP `Content-Security-Policy` (`v1.64.0`), `bb-agent.web/app` did not validate `Sec-Fetch-Site` or `Origin` against `Host` on state-changing HTTP methods (`POST`, `PUT`, `DELETE`, `PATCH`) — leaving `/api/login` and mutation routes without browser Fetch Metadata / Origin-matching CSRF defense-in-depth.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | Theseus `v1.67.0` | OpenCrabs / 2026 Hardened Harnesses | Gap |
|---|---|---|---|
| ANSI OSC (`\x1b]...`) & C0 control-char stripping | CSI only (`\x1b[...]`) | Strips CSI + OSC (`BEL`/`ST`) + C0 controls (preserving `\t`, `\n`, `\r`) | Upgrade `aci/strip-ansi` |
| Short shell output ANSI sanitization (`< 4000` chars) | Bypassed `strip-ansi` unless `> 4000` chars | Always sanitizes `shell` `:stdout`/`:stderr` regardless of length | Wire unconditional `strip-ansi` in `autonomy_wiring/post-tool-pipeline` |
| Web Deck `Sec-Fetch-Site` & `Origin` vs `Host` guard on mutations | Not checked | Rejects `Sec-Fetch-Site: cross-site`, `Origin: null`, and cross-host `Origin` on `POST`/`PUT`/`DELETE`/`PATCH` with `403` | Add `web-http/cross-origin-mutation?` & enforce in `web/app` |
| Deterministic chaos coverage | 102 probes | 104+ probes | Add 2 probes → **104 probes** |

### 2.2 Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| `aci/strip-ansi` (CSI + OSC + C0) + unconditional shell scrub | Eliminates OSC-52 clipboard injection, OSC-8 hyperlink spoofing, cursor-overwrite hiding, and raw control noise from every shell output — and saves LLM tokens by removing color codes from short test runs too. | Preserves `\t`, `\n`, `\r` verbatim so diffs, tables, and Makefiles stay intact. |
| `web-http/cross-origin-mutation?` in `web/app` | Blocks cross-site browser requests (`Sec-Fetch-Site: cross-site`, `Origin: null`, or mismatched `Origin` host) on all `POST`/`PUT`/`DELETE`/`PATCH` routes before auth/body parsing. | Non-browser clients (curl, CLI, tests without `Origin`/`Sec-Fetch-Site`) and same-origin Web Deck sessions (both `127.0.0.1` and Cloudflare Tunnel via `Host`/`X-Forwarded-Host`) pass untouched. |

### 2.3 Complexity vs. Utility Matrix

| Option | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `aci/strip-ansi` CSI+OSC+C0 + unconditional shell sanitize in `post-tool-pipeline` | Low (~15 LOC) | High (security + cleaner LLM context on every shell call) | Very Low | **IMPLEMENT** |
| 2. `web-http/cross-origin-mutation?` enforced in `web/app` | Low (~25 LOC) | High (Fetch Metadata + Origin CSRF defense-in-depth) | Very Low | **IMPLEMENT** |
| 3. Full virtual terminal emulator (PTY parser) for tool outputs | High | Low | Medium | **REJECT** |

---

## 3. Decision & Architecture

1. **`src/bb_agent/aci.clj`:**
   - Extend `strip-ansi` to strip ANSI CSI (`\x1b\[[0-9;?]*[ -/]*[@-~]`), ANSI OSC (`\x1b\][^\x07\x1b]*(?:\x07|\x1b\\)`), and C0/DEL control chars (`[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]`) while preserving `\t`, `\n`, `\r`.
2. **`src/bb_agent/autonomy_wiring.clj`:**
   - In `post-tool-pipeline`, unconditionally sanitize `shell` `:stdout` and `:stderr` via `aci/strip-ansi` before secret scrubbing / compression so short shell outputs never carry ANSI/OSC/C0 injection payloads.
3. **`src/bb_agent/web_http.clj` & `src/bb_agent/web.clj`:**
   - Add pure `cross-origin-mutation?` in `web_http.clj`: returns `true` for state-changing methods (`:post`, `:put`, `:delete`, `:patch`) when `Sec-Fetch-Site` is `"cross-site"`, OR when `Origin` is present and is `"null"` or whose `host[:port]` does not match the request `Host` (or `X-Forwarded-Host`).
   - Enforce at the top of `web/app`: when `(http/cross-origin-mutation? req)` is true, immediately return `(http/json-res 403 {:error "cross-origin-forbidden"})`.
4. **104-Probe Chaos Suite:**
   - Add `:shell-post-tool-strips-ansi-osc-and-c0-on-short-output` and `:web-deck-rejects-cross-origin-and-cross-site-mutations` to `src/bb_agent/chaos_probes_hardening.clj` (total **104** probes) and update `test/bb_agent/chaos_certification_test.clj`.
