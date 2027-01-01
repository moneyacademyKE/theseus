# ADR 0357 — Wave 19 In-Process Blood `--cdylib` Fleet (30-Engine Milestone, Authored by Theseus): `prefetch_tokens` (`v2.169.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.169.0`)
- **Builds On:** ADR 0342–0356 (`v2.154.0`–`v2.168.0`)

## Context

`bb-agent.prefetch/extract-prompt-paths` and `extract-markers` ran 5 separate `re-seq` passes (`path-token-re`, `dir-token-re`, `qualified-sym-re`, `ns-token-re`, `marker-token-re`) over every Turn-0 prompt in Babashka SCI.

## Decision

Add **`libblood_prefetch_tokens.dylib`** (`--release --emit cdylib` arm64, `@export("blood_prefetch_tokens_extract")`), authored end-to-end by Theseus (`infered-router / auto`) in `/Users/moe/blood-prefetch-tokens` (`main.blood` `560` LOC), reaching the **30-engine in-process native Blood `.dylib` milestone** with zero new `bb.edn` dependencies:
- Fuses all 5 Turn-0 prompt token extractors into one native pass returning compact JSON `{"paths":[...],"dirs":[...],"qsyms":[...],"nss":[...],"markers":[...]}` with grow-and-retry and `1<<63` non-ASCII abstention.
- Wired via `src/bb_agent/blood_prefetch_tokens.clj` (`137` LOC) into `src/bb_agent/prefetch.clj` (`extract-prompt-tokens`), preserving `extract-prompt-tokens-clj` as fallback.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`5/5` passed), `blood build --release --emit cdylib` (sha256 `46e9d55e…` verified source ↔ installed).
- **clj-kondo (`blood_prefetch_tokens.clj`, `prefetch.clj`, `blood_prefetch_tokens_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`blood-prefetch-tokens-test`, `prefetch-blood-wiring-test`, `compound-aci-prefetch-test`, `test-support-live-test`):** `0` failures, `0` errors (`9` tests / `141` assertions in `blood-prefetch-tokens-test` + `8/42` + `6/28` + live-test).
- **Benchmark (500 calls each):**
  - 10,449 B Turn-0 prompt: `0.1563 ms/call` native vs `2.0696 ms/call` Clojure (**`13.2×` speedup**).
  - 79 B short prompt: `0.0218 ms/call` native vs `0.0198 ms/call` Clojure (`0.9×`, parity).

## Consequences

- Theseus reaches the **30-engine in-process native arm64 Blood `.dylib` milestone** with zero new `bb.edn` dependencies — five consecutive waves (`v2.165.0`–`v2.169.0`) authored end-to-end by Theseus itself.
