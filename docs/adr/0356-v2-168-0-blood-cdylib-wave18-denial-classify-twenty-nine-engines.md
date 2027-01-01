# ADR 0356 — Wave 18 In-Process Blood `--cdylib` Fleet (29 Native Engines, Authored by Theseus): `denial_classify` (`v2.168.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.168.0`)
- **Builds On:** ADR 0342–0355 (`v2.154.0`–`v2.167.0`)

## Context

`bb-agent.tool-telemetry/infer-denial-attribution` runs up to 12 case-insensitive regexes against denied tool `:error/message` + `:denial/reason` strings to guarantee every denied tool call carries structured `:denial/rule` and `:denial/category` keywords.

## Decision

Add **`libblood_denial_classify.dylib`** (`118,379` bytes arm64 `--release --emit cdylib`, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` class code, `@export("blood_denial_classify")`), authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-denial-classify`:
- Accepts `(msg: [u8], flags: u64)` where `flags` bit 0 = `file-tool?` and bit 1 = `shell-tool?`, returning class codes `0..10` or `1<<63` non-ASCII abstention.
- Wired in `src/bb_agent/blood_denial_classify.clj` (`102` LOC) and `src/bb_agent/tool_telemetry.clj`, preserving `infer-denial-attribution-clj` as fallback.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`4/4` passed), `blood build --release --emit cdylib` (`118,379` bytes arm64).
- **clj-kondo (`blood_denial_classify.clj`, `tool_telemetry.clj`, `blood_denial_classify_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`blood-denial-classify-test`, `tool-telemetry-attribution-test`, `test-support-live-test`):** `Ran 16 tests containing 416 assertions. 0 failures, 0 errors.` (`74` parity cases, `0` disagreements).
- **Benchmark (500 calls each):**
  - Short message: `1.50–1.53 ms` native vs `1.67–1.69 ms` Clojure (**`1.11×–1.12×` speedup**).
  - ~10 KB error message: `99.74–101.83 ms` native vs `919.11–920.40 ms` Clojure (**`9.04×–9.22×` speedup**).

## Consequences

- Theseus now operates **29 in-process native arm64 Blood `.dylib` engines** with zero new `bb.edn` dependencies — one wave away from the 30-engine milestone.
