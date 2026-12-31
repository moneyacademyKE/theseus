# ADR 0336 — BloodDB `v0.9.0` & Babashka `v1.13.233` Capabilities: Graph-RAG Context, FFI Sessions, Dream Merge Gates & Exact AtomicMove (`v2.148.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.148.0`)
- **Context:** Upgrading BloodDB `v0.7.0 → v0.9.0` and Babashka `v1.13.232 → v1.13.233` unlocked five high-leverage native capabilities: single-call Graph-RAG `context` with pushed-down `--where` predicates and `--explain`, persistent in-process `libblooddb.dylib` sessions via `babashka.ffi 0.2.4`, branch `review` + guarded `merge` gates, field-level `blame` + streaming Parquet export, and `java.nio.file.AtomicMoveNotSupportedException`.

## Decision

Wire all five capabilities cleanly via a 4-worker disjoint swarm (zero new `bb.edn` dependencies, every module `< 310` LOC):

1. **Graph-RAG `context`, `--where`/`--explain`, `blame`, Parquet export (`src/bb_agent/blood_db_query.clj`, `memory.clj`, `semantic_memory.clj`, `bb.edn`):**
   - Collapsed `semantic_memory`'s N+1 `search` + `get-doc` loop into a single `blooddb context` call (`0` `get-doc` calls).
   - Pushed `--where status!=retracted --where status!=superseded` into compiled Blood in `memory/search-memories`, and added `memory/blame-memory`.
   - Exposed `bb blooddb:context`, `bb blooddb:blame`, and `bb blooddb:export-parquet`.
2. **In-process `libblooddb.dylib` FFI sessions (`src/bb_agent/blood_db_ffi.clj`):**
   - Bound `blooddb_open`, `blooddb_handle_exec`, `blooddb_close`, `blooddb_exec` over `/Users/moe/.local/lib/libblooddb.dylib` via `babashka.ffi`, achieving **0.055–0.073 ms/call** on repeated `get`s with transparent `:cli` fallback when the `.dylib` is absent.
3. **Branch-isolated `dream` consolidation with merge gates (`src/bb_agent/dream_branch.clj`, `dream.clj`):**
   - `dream!` writes consolidation summaries onto an isolated `dream-<ts>` branch, runs `review --overlap-threshold 0.85 --no-dangling-edges`, commits via guarded `merge --json-fields --no-dangling-edges`, and rolls back by dropping the branch on dry-run or gate failure.
4. **Exact `AtomicMoveNotSupportedException` fallback (`src/bb_agent/atomic_io.clj`):**
   - Replaced broad `Exception` catch on `Files/move` with narrow `AtomicMoveNotSupportedException` / `UnsupportedOperationException` fallback so real `IOException`s propagate honestly.

## Verification

- Combined 6 suites (`blood-db-query-test`, `blood-db-ffi-test`, `dream-branch-test`, `atomic-io-move-test`, `blood-db-test`, `test-support-live-test`): `0 failures, 0 errors`.
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `433/433` (`never-run: 0`, `ghost: 0`).
- `bb certify` (`v2.148.0`): **`100/100 (Grade A+)`**.
