# ADR 0334 — BloodDB `v0.7.0` Local Store Migration for `memory` & `semantic_memory` (`v2.146.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.146.0`)
- **Context:** Theseus persisted long-term memories (`memory.edn` / `memory.sqlite`) and cross-session summaries (`session-summaries.edn`) via full-file/full-table destructive rewrites with pure-Babashka O(N) token/BM25 scans and zero revision history or branch isolation. Meanwhile, `/Users/moe/BloodDB` (`v0.7.0`, already used by `bloodbankai`) provides a single-file Format-2 `.bdb` engine compiled in Blood with automatic revision history, O(1) snapshots, writable branches, 3-way `--json-fields` merge, native BM25 search, SIMD vectors, and directed graph edges — with zero external runtime dependencies.

## Decision

1. **Install native `/Users/moe/.local/bin/blooddb` (`v0.7.0`)** and add a thin Babashka adapter `src/bb_agent/blood_db.clj` (`374` LOC, zero new `bb.edn` dependencies) using `--lock-timeout-ms 5000` and uniform `{:ok? :exit :out :data :err :bin}` receipts.
2. **Migrate `memory.clj` and `semantic_memory.clj` onto `<home>/state/theseus.bdb` (Wave 1):**
   - Keys are namespaced `mem/<id>` and `summary/<session-id>` inside one Format-2 `--memory` `.bdb` file.
   - Auto-select `:blooddb` when `theseus.bdb` exists and `blooddb` is executable (or when explicitly configured), while keeping `:edn` and `:sqlite` intact as fallbacks.
   - `semantic_memory/index-session!` performs O(1) single-document `put!` writes; `semantic-search` uses native `blooddb search --text --prefix summary/` + recency decay.
3. **Keep `store.clj` (`usage:query` SQL) on SQLite and defer `session.clj` (`315 MB` raw turn logs) to Wave 2:** BloodDB intentionally omits ad-hoc `SELECT/GROUP BY` SQL, and `session.clj` has 40+ test suites coupled to per-session EDN files.
4. **Provide idempotent `bb blooddb:migrate` + `bb blooddb:verify` + `doctor.clj` `:blooddb` check + `state_hygiene.clj` allowlist (`"theseus.bdb"`):** Legacy `.edn` files remain untouched as read-only backup.

## Verification

- `bb-agent.blood-db-test` + `bb-agent.test-support-live-test`: `Ran 13 tests containing 67 assertions. 0 failures, 0 errors.`
- E2E regression suites (`e2e.memory-test`, `e2e.semantic-memory-test`, `e2e.doctor-test`, `e2e.state-hygiene-test`): `0 failures, 0 errors.`
- Live production migration (`bb blooddb:migrate`) verified via `bb blooddb:verify`.
- `bb lint` (`0/0`), `bb test-roster` (`429/429`), `bb certify` (`100/100 Grade A+`).
