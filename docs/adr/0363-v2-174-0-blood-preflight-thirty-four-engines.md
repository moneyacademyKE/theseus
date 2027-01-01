# ADR 0363 — Wave 24 Native Blood `libblood_preflight.dylib` FFI Engine (34th Native Engine, `v2.174.0`)

- **Date:** 2027-01-02
- **Status:** Accepted & Shipped (`v2.174.0`)
- **Authored by:** Theseus (`wave24-preflight-blood` + `wave24-preflight-land` + `wave24-pf-fix` + `wave24-pf-clj` + `wave24-pf-bloodtest` on `infered-local / infered/auto-plus`)

## Context

`bb-agent.preflight/scan-text` inspects every outbound `.md` deliverable before upload (`bb preflight`, `scan-file`). On a 20 KB / ~220-line markdown report, pure Clojure splits every line and runs 11 Java regexes per line (~2,420 `re-find` calls), even when 0 credentials or at most 1 personal-data rule (`home-directory-path`) match.

## Decision

1. **Blood engine (`/Users/moe/blood-preflight/main.blood`, `--release --emit cdylib`, `118,373` B arm64, 34th native Blood engine):**
   - `@export("blood_preflight_mask") pub fn blood_preflight_mask(text: [u8]) -> u64` backed by a `@budget(max_heap_allocs: 0)` zero-heap single-pass ASCII scanner:
     - `bits 0..7`: exact match bits for all 8 `:credential` rules (`anthropic-or-openai-key`, `github-token-classic`, `github-token-fine`, `slack-token`, `aws-access-key-id`, `google-api-key`, `telegram-bot-token`, `private-key-block`), matching `preflight.clj`'s exact boundary semantics (leading `\b` only on `sk-` and `telegram-bot-token`; no spurious lookbehinds/lookaheads on `ghp_`/`github_pat_`/`xox`/`AKIA`/`AIza`).
     - `bits 8..10`: exact match bits for all 3 `:personal-data` rules (`home-directory-path`, case-sensitive `consumer-email`, `phone-number`).
     - `bit 63` (`1 << 63`): non-ASCII (`>= 0x80`) abstention.
   - Test fixtures assembled via `cat2(a, b)` string interpolation so `main.blood` contains zero contiguous secret literals (redactor-immune).
2. **Babashka FFI adapter (`src/bb_agent/blood_preflight.clj`):**
   - `resolve-lib` (`(:lib opts) > $BLOOD_PREFLIGHT_LIB > /Users/moe/.local/lib/libblood_preflight.dylib`), `ffi-available?`, `preflight-mask-native` using `(not (zero? (bit-and m abstain-bit)))` and returning fully-qualified `:bb-agent.blood-preflight/abstain` or `:bb-agent.blood-preflight/unavailable`.
3. **Decomplected native-first wiring (`src/bb_agent/preflight.clj`):**
   - Preserves `scan-text-clj` as pure Clojure reference; keeps zero raw secret literals in `preflight.clj` (`the-rule-table-does-not-match-its-own-source` passes).
   - `mask == 0`: immediately returns `()` — zero `str/split-lines`, zero regexes!
   - `mask != 0`: filters `credential-rules` / `personal-data-rules` to ONLY the active bits and runs line-by-line scanning over just those rules for exact line numbers and masked snippets.
   - `abstain` / `unavailable`: falls back cleanly to `scan-text-clj`.
4. **Rostered `bb-agent.blood-preflight-test` in `test/bb_agent/unit_runner.clj`.**

## Verification & Measured Speedup Receipts

- **Blood toolchain:** `blood check` → `ok: check`, `blood lint` → `0 findings`, `blood test` → `16/16 passed`, `nm -gU` verified `_blood_preflight_mask`.
- **Clojure lint & tests:** `clj-kondo` → `0` errors / `0` warnings; `blood-preflight-test` + `preflight-test` → **34 tests, 355 assertions, 0 failures, 0 errors**.
- **Measured speedup (200 steady-state calls on 20 KB markdown reports, `parity=true` on all 3):**

| Workload | Native Blood FFI | Clojure ref (`-clj`) | Speedup |
|---|---:|---:|---:|
| 20 KB clean markdown report | `37.68 ms` | `1,047.72 ms` | **`27.81×`** |
| 20 KB report with 1 `/Users/` path (bit 8 only) | `170.57 ms` | `1,045.66 ms` | **`6.13×`** |
| 20 KB report with 1 credential hit | `170.97 ms` | `1,038.97 ms` | **`6.08×`** |
