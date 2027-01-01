# ADR 0350 — Wave 12 In-Process Blood `--cdylib` Fleet (25-Engine Milestone, Authored by Theseus): `taste_scope` (`v2.162.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.162.0`)
- **Builds On:** ADR 0342–0349 (`v2.154.0`–`v2.161.0`)

## Context

`bb-agent.taste-recall/one-off-clause?` (9 case-insensitive markers) and `no-persist-clause?` (negative-lookahead marker `(?! ?(?:in|to|into|for)\b)`) run on user inputs during taste distillation to prevent one-off or explicitly non-persisted instructions from polluting standing preferences.

## Decision

Add **`libblood_taste_scope.dylib`** (`132K`, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` bitmask, `@export("blood_taste_scope_mask")`) authored end-to-end by Theseus (`infered-local / infered/auto-plus`) in `/Users/moe/blood-taste-scope`, wired into `src/bb_agent/taste_recall.clj` via `src/bb_agent/blood_taste_scope.clj` (`121` LOC), preserving `one-off-clause?-clj` and `no-persist-clause?-clj` fallbacks.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`5/5` passed), `blood build --release --emit cdylib` (`132K` arm64 `.dylib`).
- **clj-kondo (`blood_taste_scope.clj`, `taste_recall.clj`, `blood_taste_scope_test.clj`):** `errors: 0, warnings: 0`.
- **Combined test suites (`blood-taste-scope-test`, `taste-test`, `test-support-live-test`):** `Ran 31 tests containing 411 assertions. 0 failures, 0 errors.` (`68` parity cases, `0` disagreements).
- **Benchmark (500 calls, warm):** `193.2 ms` native vs `2,417.5 ms` Clojure (**`12.5×` speedup**) on ~21 KB text; on tiny 19 B strings FFI arena overhead (`1.006 ms` vs `0.865 ms` / `0.9×`) is at parity.
- **Roster (`bb test-roster`):** `443/443` (`0` never-run, `0` ghost, `0` run-but-not-required).

## Consequences

- Theseus reaches the **25-engine in-process native Blood `.dylib` milestone** with zero new `bb.edn` dependencies — two consecutive engines (`libblood_tool_hints.dylib`, `libblood_taste_scope.dylib`) authored end-to-end by Theseus itself.
