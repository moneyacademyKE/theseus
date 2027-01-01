# ADR 0361 — Wave 22 Native Blood `libblood_archetypes.dylib` FFI Engine (32nd Native Engine, `v2.172.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.172.0`)
- **Authored by:** Theseus (`wave22-arch-blood` + `wave22-arch-finish` + `wave22-arch-tests` on `infered-local / infered/auto-plus`)

## Context

`bb-agent.archetypes/infer-archetype` runs on every interactive user turn (default `:auto` mode) to route engineering prompts to talk-grounded cognitive lenses while sparing casual chat and skipping `:read-only?` archetypes when explicit action intent is present. In pure Clojure, it evaluates up to 7 multi-keyword `\b...\b` intent regexes plus a 33-branch action-intent regex and word count check.

## Decision

1. **Blood engine (`/Users/moe/blood-archetypes/main.blood`, `592` LOC, `--release --emit cdylib`, `151,510` B arm64, 32nd `.dylib` in `/Users/moe/.local/lib/`):**
   - `@export("blood_archetypes_mask") pub fn blood_archetypes_mask(text: [u8]) -> u64` backed by a `@budget(max_heap_allocs: 0)` zero-heap helper (`mask_zero_heap`) operating on an in-place `[u8; 8192]` stack buffer:
     - `bits 0..6`: exact ASCII case-insensitive `\b...\b` match bits for `:security-auditor`, `:scientific-debugger`, `:spec-auditor`, `:hammock-architect`, `:dependency-steward`, `:dataflow-optimizer`, `:repl-scientist`.
     - `bit 7`: 33-branch `action-intent-pattern`.
     - `bit 8`: `>= 3` whitespace-delimited tokens.
     - `bit 63`: non-ASCII (`>= 0x80`) or `> 8192` B abstention.
2. **Babashka FFI adapter (`src/bb_agent/blood_archetypes.clj`):**
   - `resolve-lib` (`(:lib opts) > $BLOOD_ARCHETYPES_LIB > /Users/moe/.local/lib/libblood_archetypes.dylib`), `ffi-available?`, `mask-native` using `(not (zero? (bit-and m abstain-bit)))` (avoiding signed `Long/MIN_VALUE` `pos?` trap) and returning fully-qualified `:bb-agent.blood-archetypes/abstain` or `:bb-agent.blood-archetypes/unavailable`.
3. **Native-first wiring (`src/bb_agent/archetypes.clj`):**
   - Preserves `infer-archetype-clj` as pure Clojure reference.
   - Enforces one normalizing door: `infer-archetype` runs `extract-current-user-text` once (stripping Telegram group history/reply headers, including non-ASCII em dashes) and passes the clean current user text to `blood-archetypes/mask-native`.
   - Scans the 7 ordered `[arch-id bit]` pairs calling `resolve-archetype` in Clojure so `<home>/archetypes.edn` custom overrides and `:read-only?` action veto work identically.
4. **Rostered `bb-agent.blood-archetypes-test` in `test/bb_agent/unit_runner.clj`.**

## Verification & Honest Benchmark Receipts

- **Blood toolchain:** `blood check` → `ok: check`, `blood lint` → `0 findings`, `blood test` → `9/9 passed`, `nm -gU` verified `_blood_archetypes_mask`.
- **Clojure lint & tests:** `clj-kondo` → `0` errors / `0` warnings; `blood-archetypes-test` + `archetypes-test` + `archetype-live-wiring-test` → **18 tests, 266 assertions, 0 failures, 0 errors** (`66` parity cases, `0` mismatches).
- **Measured speedup (500 steady-state calls each):**

| Workload | Native Blood FFI | Clojure ref (`-clj`) | Speedup |
|---|---:|---:|---:|
| Prose (~4 KB) | `968.55 µs` | `1,378.14 µs` | **`1.42×`** |
| Canary (~4 KB) | `182.16 µs` | `212.73 µs` | **`1.17×`** |
| Group-history (~4 KB) | `256.28 µs` | `164.08 µs` | `0.64×` |
| Short (~45 B) | `13.15 µs` | `9.38 µs` | `0.71×` |

**Honest crossover note:** Native beats Clojure `1.17×–1.42×` on ~4 KB prompts where full-text multi-regex scans dominate, while short ~45 B prompts sit slightly below parity (`0.71×`, `13.15 µs` vs `9.38 µs`) due to the flat ~13 µs FFI round-trip floor.
