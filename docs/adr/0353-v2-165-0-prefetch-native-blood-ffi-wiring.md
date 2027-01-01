# ADR 0353 — Wave 15 Turn-0 Prefetch Native Blood FFI Wiring (`v2.165.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.165.0`)
- **Builds On:** ADR 0343 (`v2.155.0`), ADR 0344 (`v2.156.0`), ADR 0352 (`v2.164.0`)

## Context

`bb-agent.prefetch` runs on Turn 0 before round 1 to surface directory file lists and code-marker (`TODO`/`FIXME`/`SEC-TODO`) matches. Previously, `collect-dir-files` walked trees via Java `file-seq`, and `find-marker-files` called `(slurp ...)` on every file under `src/` (299+ files) inside Babashka SCI — even though in-process native `libblood_file_list.dylib` and `libblood_file_search.dylib` were already installed in `/Users/moe/.local/lib/`.

## Decision

Wire `bb-agent.blood-file-list/list-files!` and `bb-agent.blood-file-search/search!` into `src/bb_agent/prefetch.clj` (authored end-to-end by Theseus on `infered-router / auto`), with soundness-first abstention gates:
- Preserve `collect-dir-files-clj` and `find-marker-files-clj` as pure-Clojure references/fallbacks.
- Enforce `native-coverage-ok?` (abstaining on dot-dirs or native-skipped dirs like `target`/`dist`/`build`/`vendor`/`node_modules`), 1 MB file-size cap parity, and `:truncated?` / short `:files_scanned` checks so the native door never under-reports an `"EXHAUSTIVE"` marker scan.
- Gate both parity, abstention (`src/.cache/deep.md`, `src/target/leak.clj`, >1 MB files), and live native invocation (`wired-door-actually-calls-native-kernels-test`) in `test/bb_agent/prefetch_blood_wiring_test.clj`.

## Measured Verification Receipts

- **clj-kondo (`prefetch.clj`, `prefetch_blood_wiring_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`prefetch-blood-wiring-test`, `hybrid-batch-test`, `compound-aci-prefetch-test`, `blood-db-prefetch-codemode-test`, `test-support-live-test`):** `Ran 31 tests containing 171 assertions. 0 failures, 0 errors.`
- **Benchmark (299 `src/` files, `TODO`/`FIXME`):**
  - Cold/first run: `reference=95.17 ms`, `native-only=11.98 ms` (**`7.95×`**), `wired-total=31.63 ms` (**`3.01×`**).
  - Warm page-cache run: `reference=47.81 ms`, `native-only=12.41 ms` (**`3.85×`**), `wired-total=32.24 ms` (**`1.48×`**).

## Consequences

- Turn-0 `prefetch` eliminates 299+ Babashka SCI `slurp` calls without adding any new `.dylib` or dependency, and never sacrifices exhaustiveness guarantees.
