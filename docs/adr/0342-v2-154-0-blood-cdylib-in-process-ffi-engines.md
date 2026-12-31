# ADR 0342 — Wave 4 In-Process Blood `--cdylib` + `babashka.ffi 0.2.4` Engines: `clj_delims`, `shell_lexer` & `redact` (`v2.154.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.154.0`)
- **Context:** Subprocess Blood CLI binaries (`~2–4 ms` fork overhead) win on multi-file I/O scans but lose on per-call CPU hot paths (`clj_delims` on small files, `shell_lexer` on 60-byte commands, `redact` on tool outputs). With Blood `v0.0.28` `--emit cdylib` and Babashka `v1.13.233` built-in `babashka.ffi 0.2.4` (proven at `0.055 ms/call` on `libblooddb.dylib`), per-call CPU kernels can now run in-process with zero subprocess forks and zero new `bb.edn` dependencies.

## Decision

Compile and wire three native arm64 Blood `.dylib` engines into `/Users/moe/.local/lib/` via a 3-worker disjoint swarm (keeping graceful CLI/Clojure fallbacks when `.dylib` is absent):

1. **`libblood_clj_delims.dylib` → `blood_clj_delims.clj` + `clj_delims.clj`:**
   - Exported `@export("blood_clj_delims_diagnose")`, removed the 20 KB threshold when FFI is available so native Blood validates every Clojure file edit in-process.
   - Measured: **`0.0127 ms/call`** on `<1 KB` (**`267×` faster than CLI**), **`0.6149 ms/call`** on `core.clj` (**`62×` faster than Babashka**).
2. **`libblood_shell_lexer.dylib` → `blood_shell_lexer.clj`:**
   - Exported `@export("blood_shell_lex")`, preserved `:engine :blood` with `:transport :ffi` vs `:cli`.
   - Measured: **`0.0370 ms/call`** (**`94×` faster than CLI**).
3. **`libblood_redact.dylib` (`/Users/moe/blood-redact`) → `blood_redact.clj` + `redact.clj`:**
   - Single-pass anchor bitmask + exact 11-pattern byte scanner with zero-copy `identical?` return on clean strings and 52-case byte-for-byte parity.
   - Measured: **`0.664 ms/call`** on 100 KB dirty tool output (**`40.43×` faster than Clojure** `26.84 ms/call`).

## Verification

- Combined 4 suites (`blood-clj-delims-test`, `blood-shell-lexer-test`, `blood-redact-test`, `test-support-live-test`): `0 failures, 0 errors`.
- `clj-kondo --lint` on all Wave 4 Clojure files: `errors: 0, warnings: 0`.
- `bb test-roster`: `431/431` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
