# ADR 0343 — Wave 5 In-Process Blood `--cdylib` + `babashka.ffi` Engines: `aci`, `security` & `file_search` (`v2.155.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.155.0`)
- **Context:** Following Wave 4's in-process FFI breakthrough (`v2.154.0`), three more high-frequency per-call hot paths remained in Babashka SCI or subprocess CLI: `aci/clean-noise` (4 sequential regex/line passes on every tool output), `security/scan-injection` (prompt-injection regex scans on every tool output & memory write), and `blood_file_search` (CLI fork overhead on literal workspace searches).

## Decision

Expand the in-process arm64 Blood `.dylib` fleet (`/Users/moe/.local/lib/`) to 7 native libraries via a 3-worker disjoint swarm (zero new `bb.edn` deps, graceful Clojure/CLI fallbacks preserved):

1. **`libblood_aci.dylib` (`/Users/moe/blood-aci`) → `blood_aci.clj` + `aci.clj`:**
   - Fused native `blood_aci_strip_ansi` and `blood_aci_clean_noise` (`strip-ansi -> collapse-carriage-returns -> redact-base64 -> rle-repeated-lines`), 54-case byte-for-byte parity.
   - Measured (100 KB): **`16.8–19.1×` faster** noisy (`1.084 ms`), **`28.6–29.1×` faster** clean (`0.645 ms`).
2. **`libblood_security.dylib` (`/Users/moe/blood-security`) → `blood_security.clj` + `security.clj` (`500` LOC):**
   - Zero-heap-allocation UTF-8 byte scanner returning an 8-bit `u64` signal bitmask across all 8 injection/exfil signal families.
   - Measured (100 KB): **`14.58×` faster** clean (`0.296 ms`), **`58.70×` faster** dirty (`0.282 ms`).
3. **`libblood_file_search.dylib` (`/Users/moe/blood-file-search`) → `blood_file_search.clj`:**
   - `@export("blood_file_search")` with `:engine :blood :transport :ffi` + grow-and-retry overflow handling.
   - Measured (20×): **`39.46×` faster** than CLI on small workspaces (`0.086 ms/call`), **`1.97×` faster** on full `src/bb_agent`.

## Verification

- Combined 4 suites (`blood-aci-test`, `blood-security-test`, `blood-file-search-test`, `test-support-live-test`): `0 failures, 0 errors`.
- `clj-kondo --lint` on all Wave 5 Clojure files: `errors: 0, warnings: 0`.
- `bb test-roster`: `433/433` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
