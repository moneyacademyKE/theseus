# ADR 0355 — Wave 17 In-Process Blood `--cdylib` Fleet (28 Native Engines, Authored by Theseus): `narration_guard` (`v2.167.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.167.0`)
- **Builds On:** ADR 0342–0354 (`v2.154.0`–`v2.166.0`)

## Context

`bb-agent.turn-integrity/narration-without-mutation?` evaluates 3 complex case-insensitive regexes (`imperative-edit-re`, `text-deliverable-re`, `fake-done-claim-re`) against user prompts and assistant replies on every turn where no mutating tool succeeded.

## Decision

Add **`libblood_narration_guard.dylib`** (`134,907` bytes arm64 `--release --emit cdylib`, `@budget(max_heap_allocs: 0)` zero-heap packed-`u64` bitmask, `@export("blood_narration_guard_mask")`), authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-narration-guard`:
- Bit 0 = `imperative-edit-re`, bit 1 = `text-deliverable-re`, bit 2 = `fake-done-claim-re`, `1<<63` = clean non-ASCII abstention falling back to `narration-without-mutation?-clj`.
- Wired in `src/bb_agent/blood_narration_guard.clj` (`116` LOC) and `src/bb_agent/turn_integrity.clj`.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`7/7` passed), `blood build --release --emit cdylib` (`134,907` bytes arm64).
- **clj-kondo (`blood_narration_guard.clj`, `turn_integrity.clj`, `blood_narration_guard_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`blood-narration-guard-test`, `test-support-live-test`):** `Ran 16 tests containing 261 assertions. 0 failures, 0 errors.` (`91` hand-picked + `4,000` token-combinatorics parity cases, `0` disagreements).
- **Benchmark (500 calls each):**
  - Short input: `2.189 ms` native vs `3.640 ms` Clojure (**`1.7×` speedup**).
  - ~10 KB prose: `29.487 ms` native vs `989.299 ms` Clojure (**`33.6×` speedup**).

## Consequences

- Theseus now operates **28 in-process native arm64 Blood `.dylib` engines** with zero new `bb.edn` dependencies — and `libblood_narration_guard.dylib` wins on both short prompts (`1.7×`) and multi-KB replies (`33.6×`).
