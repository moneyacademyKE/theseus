# ADR 0349 — Wave 11 In-Process Blood `--cdylib` Fleet (24 Native Engines, Authored by Theseus): `tool_hints` (`v2.161.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.161.0`)
- **Builds On:** ADR 0342–0348 (`v2.154.0`–`v2.160.0`)

## Context

`bb-agent.tool-hints/classify-tool-failure` runs on every tool error to attach a deterministic next-step recovery hint (`:rate-limited`, `:auth-expired`, `:permission-denied`, `:timeout`, `:not-found`, `:syntax-error`, `:stale-file`, `:unsupported-input`, or `nil`) via 9 ordered regexes plus quoted-context stripping (`closest match near line`, `tip:`).

Starting with Wave 11, all implementation coding is delegated directly to Theseus (`theseus --thread ...` on `infered-local / infered/auto-plus`), with independent filesystem + test + lint verification before release.

## Decision

Add **`libblood_tool_hints.dylib`** (`132K`, zero-heap packed-`u64` return, `@export("blood_tool_hints_classify")`) built in `/Users/moe/blood-tool-hints` and wired into `src/bb_agent/tool_hints.clj` via `src/bb_agent/blood_tool_hints.clj` (`108` LOC), preserving `classify-tool-failure-clj` as pure-Clojure fallback.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`8/8` passed), `blood build --release --emit cdylib` (`132K` arm64 `.dylib`).
- **clj-kondo (`blood_tool_hints.clj`, `tool_hints.clj`, `blood_tool_hints_test.clj`):** `errors: 0, warnings: 0`.
- **Combined test suites (`blood-tool-hints-test`, `tool-hints-classify-test`, `test-support-live-test`):** `Ran 19 tests containing 192 assertions. 0 failures, 0 errors.` (`65` parity cases + `4` long-input truncation cases).
- **Benchmark (500 calls, warm):** `1.775–1.857 ms` native vs `5.440 ms` Clojure (**`3.1×` speedup** on short messages, widening on longer error payloads).
- **Roster (`bb test-roster`):** `442/442` (`0` never-run, `0` ghost, `0` run-but-not-required).

## Consequences

- Theseus now operates **24 in-process native arm64 Blood `.dylib` engines** with zero new `bb.edn` dependencies — and the first self-authored Blood `cdylib` engine written end-to-end by Theseus itself.
