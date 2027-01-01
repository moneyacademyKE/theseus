# ADR 0358 — Session EDN Round-Trip Hardening & Strict EOF Reader (`v2.169.1`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.169.1`)
- **Builds On:** ADR 0357 (`v2.169.0`)

## Context

A live headless CLI session (`cli-thread-wave20-taste-extract-finish`) exited with `Error: session payload cannot be made EDN-readable; refusing to overwrite` at `src/bb_agent/session.clj:194` with no diagnostic detail. Investigation revealed a whole class of EDN persistence defects:
1. `text-only` passed unreadable JVM `Keyword` / `Symbol` objects (e.g. `(keyword "a b")`, `(keyword "")`, `(keyword ":bad")`, `(symbol "true")`) straight through.
2. Raw `pr-str` at 7 sites inherited ambient `*print-length*`, `*print-level*`, `*print-meta*`, `*print-dup*`, and `*print-namespace-maps*` bindings (silently truncating vectors or emitting unreadable `#`/`#=(...)`).
3. Post-serialization `redact-secrets` could corrupt EDN quoting on attempts 1–2 and was skipped completely on attempt 3 (`text-only`).
4. `edn/read-string` stops after the first form and silently ignored torn/concatenated tails (`[{...}] {:broken "cut"`), so `load-turns` and `read-turns-or-recover-locked!` never fired `quarantine-and-recover-locked!` and memoised torn files without archiving `.corrupt-*`.

## Decision

Close the entire defect class in `src/bb_agent/session.clj` (authored end-to-end by Theseus):
- Introduce `safe-pr-str` pinning all 5 dynamic printer vars and route all 7 serialization sites through it (verified by an absence gate pinning exactly one raw `(pr-str` in `session.clj`).
- Verify keyword/symbol readability via `edn-token?` against the EDN reader, degrade unreadable tokens to strings, convert sets → vectors in `coerce-edn`, and run `redact-leaves` on string leaves before serialization across all 3 attempts.
- Attach `:turns`, `:edn/errors`, and `:payload-samples` to refusal `ex-data` in `round-trip-fault`.
- Replace `edn/read-string` with strict `read-session-payload` (`PushbackReader` + `edn/read {:eof ::eof}` requiring EOF on the second read) across `load-turns`, `read-turns-or-recover-locked!`, and `round-trip-fault`.

## Measured Verification Receipts

- **clj-kondo (`session.clj`, `session_edn_roundtrip_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`session-edn-roundtrip-test`, `session-writer-class-test`, `test-support-live-test`):** `Ran 25 tests containing 148 assertions. 0 failures, 0 errors.`
- **Quarantine archive proof:** Verified live `.corrupt-*` archive creation on both `sick-session.edn` and `torn-session.edn` before salvage overwrite.
