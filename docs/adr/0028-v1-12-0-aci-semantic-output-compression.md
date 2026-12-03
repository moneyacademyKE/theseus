# ADR 0028: Semantic Tool Output Compression & ACI Ergonomics (`v1.12.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Verbose test runs, progress-bar `\r` spam, ANSI escapes, duplicated JVM stack frames, and multi-megabyte JSON/diff outputs waste context tokens and bury failure root causes.

## Decision

Add `src/bb_agent/aci.clj` (zero new dependencies) + `tool/common/compress-output` + `bb aci`:
- Noise cleanup pipeline (`strip-ansi` → `collapse-carriage-returns` → `redact-base64` → `rle-repeated-lines`).
- Test-runner distillers (`clojure.test`, `node:test`, `pytest`, `cargo test`, `go test`, `jest`) preserving failures verbatim while collapsing passing chatter.
- Stack-trace frame dedupe, oversized unified diff summarizer, JSON/EDN structure-aware compressors, 1-based `view-window`, head/tail windowing, and actionable exit-code diagnostics (`diagnose-exit`).

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 174/174 suites named & required, 0 never-run.
- `bb-agent.aci-test`: 4 tests, 24 assertions, 0 failures, 0 errors.
