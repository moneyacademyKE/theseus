# ADR 0345 — Wave 7 In-Process Blood `--cdylib` Fleet (14 Native Engines): `session_search`, `codegraph`, `coords`, and `knowledge` (`v2.157.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.157.0`)
- **Supersedes / Builds On:** ADR 0342 (`v2.154.0`), ADR 0343 (`v2.155.0`), ADR 0344 (`v2.156.0`)

## Context

Following Waves 4–6 (`v2.154.0`–`v2.156.0`), Theseus operated 10 in-process native arm64 `--release --emit cdylib` engines via Babashka `v1.13.233`'s built-in `babashka.ffi 0.2.4` (`libblooddb`, `libblood_clj_delims`, `libblood_shell_lexer`, `libblood_redact`, `libblood_aci`, `libblood_security`, `libblood_file_search`, `libblood_brain_search`, `libblood_file_list`, `libblood_session_scan`). Four high-value native Blood kernels (`blood-session-search`, `blood-codegraph`, `blood-coords`, `blood-knowledge`) still forked a subprocess (`~3.4–3.6 ms` spawn floor) on every invocation.

## Decision

Export C-ABI `@export` entrypoints from all four Blood crates using `--release --emit cdylib`, install their signed arm64 shared libraries atomically into `/Users/moe/.local/lib/`, and upgrade each corresponding Babashka adapter to prefer `:engine :blood :transport :ffi` via `babashka.ffi` with grow-and-retry output buffers, while preserving clean `:transport :cli` (and Babashka) fallbacks and zero new `bb.edn` dependencies:

1. **`libblood_session_search.dylib` (`245K`)** — `@export("blood_session_search")` in `/Users/moe/blood-session-search`, wired in `src/bb_agent/blood_session_search.clj`.
2. **`libblood_codegraph.dylib` (`229K`)** — `@export("blood_codegraph")` in `/Users/moe/blood-codegraph`, wired in `src/bb_agent/blood_codegraph.clj`.
3. **`libblood_coords.dylib` (`262K`)** — `@export("blood_coords")` in `/Users/moe/blood-coords`, wired in `src/bb_agent/blood_coords.clj` (also using `std.sys.FileKind` to avoid redundant directory stats and clearing the pre-existing `clj-kondo` info in `normalize-roots`).
4. **`libblood_knowledge.dylib` (`359K`)** — `@export("blood_knowledge_guards")` in `/Users/moe/blood-knowledge`, wired in `src/bb_agent/blood_knowledge.clj` (also clearing 2 pre-existing `lint[empty_catch_swallow]` findings in `guards.blood`).

## Measured Verification Receipts

| Engine | Shared Library | FFI Latency | CLI Latency | Speedup | Blood Tests | Babashka Suite |
| :--- | :--- | :---: | :---: | :---: | :---: | :---: |
| `blood-session-search` | `libblood_session_search.dylib` (`245K`) | `0.124 ms` | `3.611 ms` | **29.2×** | 9/9 | `5` tests / `94` assertions |
| `blood-codegraph` | `libblood_codegraph.dylib` (`229K`) | `14.41 ms` | `18.55 ms` | **1.29×** | 3/3 | `7` tests / `49` assertions |
| `blood-coords` | `libblood_coords.dylib` (`262K`) | `0.148–0.164 ms` | `3.429–3.607 ms` | **21.4×–23.2×** | 5/5 | `13` tests / `216` assertions (w/ tier1) |
| `blood-knowledge` | `libblood_knowledge.dylib` (`359K`) | `13.14 ms` | `24.97 ms` | **1.90×** | 11/11 | `5` tests / `39` assertions |

- **Combined verification (`6` namespaces):** `Ran 38 tests containing 422 assertions. 0 failures, 0 errors.`
- **Lint (`clj-kondo` on all 8 Wave 7 Clojure files):** `errors: 0, warnings: 0`.
- **Roster (`bb test-roster`):** `433/433` rostered (`0` never-run, `0` ghost, `0` run-but-not-required, `0` unparsed).

## Consequences

- Theseus now runs a **14-engine in-process native Blood `.dylib` fleet** with zero subprocess forks on all 14 paths and zero new `bb.edn` dependencies.
- Only `blood-rsi-evidence` remains CLI-only among the native Blood helper fleet.
- Every adapter remains testable in isolation via `:no-ffi? true` (forcing `:transport :cli`), `:bin` override, or env-var library path override (`BLOOD_*_LIB`).
