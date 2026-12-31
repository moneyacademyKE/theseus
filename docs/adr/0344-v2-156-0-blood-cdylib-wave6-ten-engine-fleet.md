# ADR 0344 — Wave 6 In-Process Blood `--cdylib` Fleet (10 Native Engines): `brain_search`, `file_list` & `session_scan` (`v2.156.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.156.0`)
- **Context:** Wave 3 (`v2.153.0`) wired `blood-brain-search`, `blood-file-list`, and `blood-session-scan` into `brain.clj`, `repo_map.clj`, and `stats.clj` via CLI subprocesses (`~3.4–4.2 ms` fork overhead per call). Converting all three to `--release --emit cdylib` and calling them in-process via `babashka.ffi 0.2.4` eliminates the subprocess wall completely and completes a **10-engine in-process arm64 Blood `.dylib` fleet** with zero new `bb.edn` dependencies.

## Decision

1. **`libblood_brain_search.dylib` → `blood_brain_search.clj`:** `@export("blood_brain_search")` with `:transport :ffi` (`0.076–0.160 ms/call`, **`22–44×` faster than CLI**).
2. **`libblood_file_list.dylib` → `blood_file_list.clj`:** `@export("blood_file_list")` with `:transport :ffi` (`0.644 ms/call` on `src/bb_agent`, **`6.6×` faster than CLI**, **`2.8×` faster than Babashka**).
3. **`libblood_session_scan.dylib` → `blood_session_scan.clj`:** `@export("blood_session_scan")` with `:transport :ffi` (`0.093 ms/call`, **`37.5×` faster than CLI**).

## Verification

- Combined 4 suites (`blood-brain-search-test`, `blood-file-list-test`, `blood-session-scan-test`, `test-support-live-test`): `0 failures, 0 errors`.
- `clj-kondo --lint` on all Wave 6 Clojure files: `errors: 0, warnings: 0`.
- `bb test-roster`: `433/433` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
