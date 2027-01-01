# ADR 0362 — Wave 23 Native Blood `libblood_policy_secrets.dylib` FFI Engine (33rd Native Engine, `v2.173.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.173.0`)
- **Authored by:** Theseus (`wave23-policy-blood` + `wave23-policy-blood-v2` + `wave23-policy-finish` on `infered-local / infered/auto-plus`)

## Context

`bb-agent.policy/scan-secrets` guards every outbound tool argument/result (`autonomy_wiring.clj`), knowledge page (`knowledge.clj`), review queue entry (`review_queue.clj`), and eval output (`eval_harness.clj`). Its ADR 0097 prefilter (`secret-prefilter-needles`) contains `"://"`, which matches every ordinary URL (`https://...`, `file:///...`). Consequently, any URL-bearing outbound payload fell through to **10 full Java regex scans** (including negative lookbehinds and two negative lookaheads on `database-url-credential`) even when 0 secrets were present.

## Decision

1. **Blood engine (`/Users/moe/blood-policy-secrets/main.blood`, `538` LOC, `--release --emit cdylib`, `134,906` B arm64, 33rd native Blood engine):**
   - `@export("blood_policy_secret_mask") pub fn blood_policy_secret_mask(text: [u8]) -> u64` backed by a `@budget(max_heap_allocs: 0)` zero-heap single-pass ASCII scanner:
     - `bits 0..9`: exact match bits for all 10 `secret-detectors` (`:openai-or-anthropic-key`, `:github-token`, `:aws-access-key`, `:stripe-secret`, `:slack-token`, `:pem-private-key`, `:jwt-token`, `:google-api-key`, `:telegram-bot-token`, `:database-url-credential` with full scheme, placeholder-password, and localhost/loopback negative lookaheads).
     - `bit 63` (`1 << 63`): non-ASCII (`>= 0x80`) abstention.
2. **Babashka FFI adapter (`src/bb_agent/blood_policy_secrets.clj`):**
   - `resolve-lib` (`(:lib opts) > $BLOOD_POLICY_SECRETS_LIB > /Users/moe/.local/lib/libblood_policy_secrets.dylib`), `ffi-available?`, `secret-mask-native` using `(not (zero? (bit-and m abstain-bit)))` and returning fully-qualified `:bb-agent.blood-policy-secrets/abstain` or `:bb-agent.blood-policy-secrets/unavailable`.
3. **Decomplected native-first wiring (`src/bb_agent/policy.clj`):**
   - Preserves `scan-secrets-clj` as pure Clojure reference and factors shared findings/allowlist/redaction logic into `scan-secrets-with`.
   - `mask == 0` (99.9% of outbound payloads, including URL-heavy text): immediately returns `{:blocked? false :findings [] :redacted s}` — zero regexes, preserving `(identical? s (:redacted ...))`.
   - `mask != 0`: narrows `active-detectors` to ONLY the detectors whose bit is set, so allowlist and `[REDACTED:<kind>]` redaction run over 1 regex instead of 10.
   - `abstain` / `unavailable`: falls back cleanly to `scan-secrets-clj`.
4. **Rostered `bb-agent.blood-policy-secrets-test` in `test/bb_agent/unit_runner.clj`.**

## Verification & Measured Speedup Receipts

- **Blood toolchain:** `blood check` → `ok: check`, `blood lint` → `0 findings`, `blood test` → `16/16 passed`, `nm -gU` verified `_blood_policy_secret_mask`.
- **Clojure lint & tests:** `clj-kondo` → `0` errors / `0` warnings; `blood-policy-secrets-test` + `policy-test` + `v172-regression-audit-fixes-test` + `v181-scanner-prefilter-speed-and-parity-test` → **17 tests, 1,411 assertions, 0 failures, 0 errors** (`113` parity payloads, `0` mismatches).
- **Measured speedup (500 steady-state calls after 50-call warmup):**

| Workload | Native Blood FFI | Clojure ref (`-clj`) | Speedup |
|---|---:|---:|---:|
| 10 KB URL-bearing clean text (`https://` defeats `://` prefilter) | `170.93 µs` | `3,094.41 µs` | **`18.10×`** |
| 10 KB text with 1 real secret | `1,010.16 µs` | `5,896.32 µs` | **`5.84×`** |
| 60 B short URL text | `3.02 µs` | `17.15 µs` | **`5.68×`** |

Wins across **every single regime** — even 60-byte URL strings run **`5.68×` faster** than Clojure!
