# ADR 0347 — Wave 9 In-Process Blood `--cdylib` Fleet (20-Engine Milestone): `brace_delims`, `hashline`, and `repo_symbols` (`v2.159.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.159.0`)
- **Builds On:** ADR 0342–0346 (`v2.154.0`–`v2.158.0`)

## Context

After Wave 8 (`v2.158.0`, 17 engines), three high-frequency pure-Clojure loops still burned Babashka SCI cycles on every edit, hashline read, or repo-map index build:
1. `tool.file-edit/delimiter-balance` — character-by-character `.charAt` `loop/recur` over brace-language files on every `edit_file` call.
2. `hashline/annotate-lines` — allocates a fresh `MessageDigest/getInstance("SHA-256")` + `format` on every line of every hashlined file read.
3. `repo_map/{extract-ns,extract-symbols,extract-deps}` — runs 3 separate regex passes per file across 290+ source files during `build-index`.

## Decision

Build three brand-new native arm64 `--release --emit cdylib` Blood engines, taking the in-process `babashka.ffi 0.2.4` fleet to the **20-engine milestone** with zero new `bb.edn` dependencies:

1. **`libblood_brace_delims.dylib` (`148K`)** — zero-heap `@budget(max_heap_allocs: 0)` stack scanner returning a packed `u64` (zero output buffer copy), wired into `src/bb_agent/tool/file_edit.clj` via `src/bb_agent/blood_brace_delims.clj` (`delimiter-balance-clj` fallback).
2. **`libblood_hashline.dylib` (`164K`)** — pure native arm64 FIPS 180-4 SHA-256 line annotator with grow-and-retry, wired into `src/bb_agent/hashline.clj` via `src/bb_agent/blood_hashline.clj` (`annotate-lines-clj` fallback).
3. **`libblood_repo_symbols.dylib` (`180K`)** — fused single-pass multi-language `{:ns :symbols :deps}` extractor across 7 language families, wired into `src/bb_agent/repo_map.clj` (`extract-ns`, `extract-symbols`, `extract-deps`, and fused single-call `build-index`) via `src/bb_agent/blood_repo_symbols.clj`.

## Measured Verification Receipts

| Engine | Shared Library | FFI Latency | Clojure Baseline | Speedup | Parity Proof |
| :--- | :--- | :---: | :---: | :---: | :--- |
| `blood-brace-delims` | `libblood_brace_delims.dylib` (`148K`) | `0.137 ms/call` (34 KB) | `29.542 ms/call` | **215.56×** | 46 synthetic + 3 real `.blood` files |
| `blood-hashline` | `libblood_hashline.dylib` (`164K`) | `2.531 ms/call` (`core.clj`) | `6.161 ms/call` | **2.43×** | FIPS 180-4 + byte-for-byte `core.clj` |
| `blood-repo-symbols` | `libblood_repo_symbols.dylib` (`180K`) | `1.75 ms/pass` (30 files) | `9.92 ms/pass` | **5.66×** | 7 languages + **0 mismatches across all 290 `src/**/*.clj` files** |

## Consequences

- Theseus now operates **20 in-process native arm64 Blood `.dylib` engines** via `babashka.ffi 0.2.4` with zero new `bb.edn` dependencies.
- Test roster grows from `435 → 438` (`0` never-run, `0` ghost, `0` run-but-not-required).
