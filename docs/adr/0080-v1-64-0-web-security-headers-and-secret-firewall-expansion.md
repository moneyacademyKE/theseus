# ADR 0080 — Web Deck HTTP Security Headers (CSP / `frame-ancestors` / `nosniff` / `Referrer-Policy`) & Secret Firewall Expansion (Google/Gemini, Telegram Bot & DB URL Credentials) (`v1.64.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.64.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent web-UI & secret-firewall audits (OpenCode CVE-2026-22813, Claude Code / Codex secret-redaction studies)

## Context

Two concrete defense-in-depth gaps were confirmed by direct inspection of `src/bb_agent/web_http.clj`, `src/bb_agent/web.clj`, and `src/bb_agent/policy.clj`:

1. **Missing HTTP-Level Security Headers on the Web Deck (`src/bb_agent/web_http.clj`, `src/bb_agent/web.clj`):**
   - `web/index.html` relied solely on a `<meta http-equiv="Content-Security-Policy">` tag, which browsers ignore for `frame-ancestors` (clickjacking protection) and which does not apply to API or static responses.
   - `web-http/respond` emitted only `Content-Type` and `Cache-Control`, omitting `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer`, and an HTTP `Content-Security-Policy` header with `object-src 'none'; frame-ancestors 'none'`.

2. **Ecosystem Credential Blind Spots in `policy/scan-secrets` (`src/bb_agent/policy.clj`):**
   - `policy/secret-detectors` covered OpenAI/Anthropic `sk-`, GitHub `gh*`, AWS `AKIA`, Stripe `sk_live_`, Slack `xox*`, PEM private keys, and JWTs — but missed three high-value credential classes actively present in Theseus deployments:
     - **Google / Gemini API keys** (`AIza[0-9A-Za-z_-]{35}`),
     - **Telegram Bot tokens** (`\d{8,11}:AA[A-Za-z0-9_-]{33}`),
     - **Database / Redis / AMQP URLs with embedded passwords** (e.g. `postgres://user:s3cr3tPass99@db.internal:5432/prod`), while excluding obvious dummy placeholder passwords (`password`, `changeme`, `example`, `secret`, `your-*`) to prevent false-positive fatigue.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | OpenCode / OpenHands / Claude Code (2026) | Theseus `v1.63.0` | Theseus `v1.64.0` (Target) |
|---|---|---|---|---|
| HTTP `X-Content-Type-Options: nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` | Present | Recommended after CVE-2026-22813 | Artifact route only (`nosniff`) | Uniform on every `web-http/respond` response |
| HTTP `Content-Security-Policy` with `object-src 'none'; frame-ancestors 'none'` | Present | Recommended | `<meta>` tag only (no `frame-ancestors` enforcement) | HTTP response header on `/` & `/index.html` |
| Secret Firewall: Google/Gemini API key (`AIza...`) & Telegram Bot token (`<id>:AA...`) | Partial | Varies | Missing | Detected & redacted in `policy/scan-secrets` (pre-tool + post-tool) |
| Secret Firewall: Embedded DB/Redis/AMQP URL credentials with placeholder exclusion | Partial | Context-aware filtering | Missing | Detected & redacted with placeholder exclusion (`password`, `changeme`, `example`, `secret`, `your-*`) |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Add `nosniff`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` to `web-http/respond` + HTTP `Content-Security-Policy` on HTML shell in `web.clj` | Trivial (~10 LOC) | High — closes clickjacking, MIME-sniffing, and meta-CSP gaps across the entire Web Deck | Mirrors existing `web/index.html` directives verbatim + adds `object-src 'none'; frame-ancestors 'none'`; zero UI breakage | **Ship** |
| Add `:google-api-key`, `:telegram-bot-token`, `:database-url-credential` to `policy/secret-detectors` | Very Low (~10 LOC) | High — protects Theseus's own Gemini/Telegram/DB credentials across pre-tool firewall and post-tool output scrubber | Placeholder negative-lookahead prevents test/doc false positives | **Ship** |

## Decision

1. Add `"X-Content-Type-Options" "nosniff"`, `"X-Frame-Options" "DENY"`, and `"Referrer-Policy" "no-referrer"` to `bb-agent.web-http/respond`.
2. Add HTTP header `"Content-Security-Policy"` (`default-src 'self'; script-src 'self'; style-src 'self' 'unsafe-inline'; img-src 'self' data: https:; connect-src 'self'; font-src 'self'; object-src 'none'; base-uri 'self'; form-action 'self'; frame-ancestors 'none'`) on `web/index.html` responses in `bb-agent.web/static-res`.
3. Add `:google-api-key`, `:telegram-bot-token`, and `:database-url-credential` detectors to `bb-agent.policy/secret-detectors`.
4. Add Red/Green TDD tests in `test/bb_agent/v164_web_headers_and_secret_firewall_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_hardening.clj` (bringing the chaos suite to **96 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Every Web Deck route (static + API) carries defense-in-depth HTTP headers automatically, and `autonomy_wiring` pre-tool firewall + post-tool output scrubber immediately inherit the 3 new credential detectors with zero changes to `autonomy_wiring.clj`.
- Zero overlap with parallel-session WIP files.
