# ADR 0360 — Wave 21 Native Blood `libblood_progress_guard.dylib` FFI Engine (31st Native Engine, `v2.171.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.171.0`)
- **Authored by:** Theseus (`wave22-pg-blood` + `wave22-pg-clj` + `wave22-pg-polish` + `wave22-pg-testfix` on `infered-local / infered/auto-plus`)

## Context

`bb-agent.progress-guard` runs on every tool round to classify edit refusals (`edit-succeeded?`), shell verification commands (`verification-passed?`), and normalized error fingerprints (`error-signature`, 7 sequential `str/replace` passes + 90-char clip). All three are pure ASCII byte scans / compact transforms with zero JSON roundtrips.

## Decision

1. **Blood engine (`/Users/moe/blood-progress-guard/main.blood`, `463` LOC, `--release --emit cdylib`, `168,234` B arm64, 31st `.dylib` in `/Users/moe/.local/lib/`):**
   - `@export("blood_pg_classify_mask") pub fn blood_pg_classify_mask(text: [u8]) -> u64` backed by a `@budget(max_heap_allocs: 0)` zero-heap helper:
     - bit `0` (`1 << 0`): all 17 case-insensitive refusal markers (`edit-succeeded?`).
     - bit `1` (`1 << 1`): all 15 case-insensitive `\b...\b` shell verification tokens including `blood:(scan|brain|graph|bench|watch)` (`verification-passed?`).
     - bit `63` (`1 << 63`): non-ASCII abstention (`>= 0x80`).
   - `@export("blood_pg_error_sig") pub fn blood_pg_error_sig(msg: [u8], mut out: [u8]) -> u64`:
     - Exact 7-pass normalization (`lowercase -> asymmetric 0..120 quote span -> <path> -> line # -> :# -> 3+-digit # -> ws collapse + trim + 90-byte clip`), bit `62` overflow grow-and-retry, bit `63` non-ASCII abstention.
2. **Babashka FFI adapter (`src/bb_agent/blood_progress_guard.clj`):**
   - `resolve-lib` (`(:lib opts) > $BLOOD_PROGRESS_GUARD_LIB > /Users/moe/.local/lib/libblood_progress_guard.dylib`), `ffi-available?`, `classify-mask-native`, `refusal-message-native?`, `verify-shell-cmd-native?`, `error-sig-native` (128-byte initial buffer + grow-and-retry). Uses fully-qualified `:bb-agent.blood-progress-guard/unavailable` and `:bb-agent.blood-progress-guard/abstain` sentinels.
3. **Native-first wiring (`src/bb_agent/progress_guard.clj`):**
   - Preserves `error-signature-clj`, `refusal-message?-clj`, and `verify-shell-cmd?-clj`; wires `error-signature`, `refusal-message?`, and `verify-shell-cmd?` native-first with clean fallback on abstain/unavailable.
4. **Rostered `bb-agent.blood-progress-guard-test` in `test/bb_agent/unit_runner.clj`.**

## Verification & Honest Benchmark Receipts

- **Blood toolchain:** `blood check` → `ok: check`, `blood lint` → `0 findings`, `blood test` → `11/11 passed`, `nm -gU` verified `_blood_pg_classify_mask` and `_blood_pg_error_sig`.
- **Clojure lint & tests:** `clj-kondo` → `0` errors / `0` warnings; `blood-progress-guard-test` + `progress-guard-test` + `progress-guard-churn-test` → **50 tests, 552 assertions, 0 failures, 0 errors**.
- **Measured speedup (500 steady-state calls each):**

| Workload | Clojure ref (`-clj`) | Native Blood FFI | Speedup |
|---|---:|---:|---:|
| `refusal-1.3KB-full-scan` (non-matching) | `90.17 ms` | `6.70 ms` | **`13.46×`** |
| `error-sig-500B` (stacktrace) | `79.51 ms` | `12.07 ms` | **`6.59×`** |
| `shell-1.25KB-full-scan` (non-matching) | `11.97 ms` | `6.52 ms` | **`1.84×`** |
| `error-sig-short` (short line) | `3.65 ms` | `6.98 ms` | `0.52×` |
| Early-match 1 KB (`refusal`/`shell` at byte 0) | `0.11–0.24 ms` | `2.04–5.39 ms` | `0.04–0.06×` |

**Honest crossover note:** Native wins decisively on full-scan payloads (`13.46×` refusal, `6.59×` 500 B stacktrace, `1.84×` shell-verify), while ~13–14 µs/call FFI fixed floor means tiny strings or byte-0 regex short-circuits remain faster in JVM.
