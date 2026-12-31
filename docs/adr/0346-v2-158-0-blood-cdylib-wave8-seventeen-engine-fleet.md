# ADR 0346 — Wave 8 In-Process Blood `--cdylib` Fleet (17 Native Engines): `rsi_evidence`, `tg_html`, and `anti_slop` (`v2.158.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.158.0`)
- **Builds On:** ADR 0342–0345 (`v2.154.0`–`v2.157.0`)

## Context

After Wave 7 (`v2.157.0`), 14 native Blood engines ran in-process via `babashka.ffi 0.2.4`, leaving only `blood-rsi-evidence` on CLI-only subprocesses among existing Blood helpers, while two hot pure-Clojure text/scan engines (`telegram_rich/to-html` on every Telegram reply/stream and `anti_slop/detect-file-slop` across repo quality gates) still ran 9–17 sequential regex passes inside Babashka SCI.

## Decision

Complete the 15/15 sweep of existing Blood CLI helpers and add two brand-new native arm64 `--release --emit cdylib` engines, taking the in-process fleet to **17 engines** with zero new `bb.edn` dependencies:

1. **`libblood_rsi_evidence.dylib` (`358K`)** — `@export("blood_rsi_evidence")` in `/Users/moe/blood-rsi-evidence`, wired in `src/bb_agent/blood_rsi_evidence.clj` (`:engine :blood :transport :ffi` with `:transport :cli` fallback).
2. **`libblood_tg_html.dylib` (`180K`)** — new `/Users/moe/blood-tg-html` crate exporting `@export("blood_tg_html_render")`, wired into `src/bb_agent/telegram_rich.clj` via `src/bb_agent/blood_tg_html.clj` with `to-html-clj` fallback.
3. **`libblood_anti_slop.dylib` (`197K`)** — new `/Users/moe/blood-anti-slop` crate exporting `@export("blood_anti_slop_scan")`, wired into `src/bb_agent/anti_slop.clj` via `src/bb_agent/blood_anti_slop.clj` with `detect-file-slop-clj` fallback.

## Measured Verification Receipts

| Engine | Shared Library | FFI Latency | Baseline Latency | Speedup | Parity Proof |
| :--- | :--- | :---: | :---: | :---: | :--- |
| `blood-rsi-evidence` | `libblood_rsi_evidence.dylib` (`358K`) | `0.122 ms` (`110.2 ms` / 85k rows) | `3.658 ms` CLI (`1,191.8 ms` bb) | **30.0×** vs CLI (**10.8×** vs bb) | 9/9 Blood tests + exact CLI/bb parity |
| `blood-tg-html` | `libblood_tg_html.dylib` (`180K`) | `0.539 ms` (~20 KB md) | `6.662 ms` Clojure | **12.36×** | 48-case byte-for-byte parity |
| `blood-anti-slop` | `libblood_anti_slop.dylib` (`197K`) | `2.902 ms/pass` | `116.386 ms/pass` Clojure | **40.10×** | **0 mismatches across all 283 `src/**/*.clj` files** |

## Consequences

- **100% of existing native Blood CLI helpers (15/15)** now execute in-process via `babashka.ffi` with zero subprocess forks.
- **17 native Blood `.dylib` engines** operate in `/Users/moe/.local/lib/` with uniform grow-and-retry C ABI, env-var library override, and transparent fallback.
- Test roster grows from `433 → 435` (`0` never-run, `0` ghost, `0` run-but-not-required).
