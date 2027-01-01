# ADR 0359 — Wave 20 Native Blood `blood_taste_extract` FFI Kernel (`v2.170.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.170.0`)
- **Authored by:** Theseus (`wave20-taste-extract-v3` + `wave20-taste-wire` + `wave20-taste-polish` on `infered-local / infered/auto-plus`)

## Context

`bb-agent.taste/extract-taste-signals` runs on every user turn to distill explicit preferences, corrections, and avoidance rules into structured signal maps (`:polarity`, `:domain`, `:rule`, `:prefer-terms`, `:avoid-terms`, `:source`). Wave 12 (`v2.162.0`, ADR 0350) already shipped `/Users/moe/blood-taste-scope` (`libblood_taste_scope.dylib`) with `scope_mask` / `blood_taste_scope_mask` for one-off and no-persist scope detection.

Extending the existing `libblood_taste_scope.dylib` with `@export("blood_taste_extract")` lets the extractor call `scope_mask` directly in native code with zero duplication and zero new `.dylib` files (fleet remains 30 `.dylib`s, gaining a second exported kernel on `libblood_taste_scope.dylib`).

## Decision

1. **Blood kernel (`/Users/moe/blood-taste-scope/main.blood`, `1,180` LOC, `--release --emit cdylib`, `201,303` B arm64):**
   - Exported `@export("blood_taste_extract") pub fn blood_taste_extract(text: [u8], mut output: [u8]) -> u64` alongside `blood_taste_scope_mask`.
   - Implements ASCII scanner toolkit, `ts_norm_term`/`ts_ftt`, whole-sentence `\b` `ts_infer_domain` (`:ui > :prose > :ops > :code` precedence), `ts_strip_framing`, clause splitting (`ts_split`), ordered head patterns (`ts_pat`/`ts_head`), lazy `over`/`instead of` splitting (`ts_over_split`), explicit + natural-line templates invoking `scope_mask` directly, deduplication, and JSON emission.
   - Return-code contract: bit 63 (`abstain-bit`) abstains on any non-ASCII byte (`>= 0x80`); bit 62 (`overflow-bit`) requests grow-and-retry with exact required length in bits `0..61`.
2. **Babashka FFI adapter (`src/bb_agent/blood_taste_scope.clj`):**
   - Lenient `blood_taste_extract` symbol binding (older dylibs without the symbol still load cleanly and return `:bb-agent.blood-taste-scope/unavailable`).
   - Added `extract-native` (1- and 2-arity, `:lib` + `:capacity` opts, grow-and-retry up to `max-grow-attempts` / `65,536` B).
3. **Native-first dispatcher (`src/bb_agent/taste.clj`):**
   - Preserved `extract-taste-signals-clj` as the pure-Clojure reference.
   - `extract-taste-signals` guards `recall/strip-group-history` with cheap literal substring checks (`group-history-wrapped?`), calls `scope/extract-native`, short-circuits `(= "[]" native) -> []` before Cheshire (avoiding JSON parse on the 99% no-signal turn path), keywordizes `:polarity`/`:domain`/`:source` via `(json/parse-string native true)`, and falls back cleanly to `extract-taste-signals-clj` on `:bb-agent.blood-taste-scope/abstain` or `:bb-agent.blood-taste-scope/unavailable`.

## Verification & Honest Benchmark Receipts

- **Blood toolchain:** `blood check` → `ok: check`, `blood lint` → `0 findings`, `blood test` → `12/12 passed`.
- **Clojure lint & tests:** `clj-kondo` → `0` errors / `0` warnings; `bb-agent.blood-taste-scope-test` + `bb-agent.taste-test` → **34 tests, 512 assertions, 0 failures, 0 errors** (`74/74` extraction parity cases with `0` mismatches, `:capacity 16` overflow-grow-retry, non-ASCII abstention, missing-lib fallback).
- **Measured speedup (500 steady-state calls each, `parity=true` on all 4):**

| Workload | Raw FFI (`extract-native`) | End-to-end (`extract-taste-signals`) | Clojure ref (`-clj`) | Raw speedup | E2E speedup |
|---|---:|---:|---:|---:|---:|
| Normal turn, no taste (`1,120 B`) | `12.48 ms` | `12.02 ms` | `20.43 ms` | **`1.64×`** | **`1.70×`** |
| 1 signal in prose (`860 B`) | `14.44 ms` | `44.22 ms` | `27.30 ms` | **`1.89×`** | `0.62×` |
| Dense 24 clauses (`1,060 B`) | `36.86 ms` | `179.45 ms` | `143.24 ms` | **`3.89×`** | `0.80×` |
| Short (`27 B`) | `11.11 ms` | `21.93 ms` | `8.29 ms` | `0.75×` | `0.38×` |

**Honest crossover note:** Raw Blood beats Babashka `1.64×–3.89×` across 860–1,120 B inputs, and the `(= "[]" native) -> []` fast-path delivers **`1.70×` end-to-end** on the 99% common no-signal turn path. On short or multi-signal inputs, Cheshire JSON decoding adds a fixed floor (`~30–140 ms / 500 calls`), reinforcing our FFI crossover discipline: zero-heap bitmasks/scalars and empty-return fast paths win immediately; multi-map JSON roundtrips only win end-to-end once input work dominates decode cost.
