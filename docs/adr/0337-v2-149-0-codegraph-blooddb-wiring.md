# ADR 0337 — CodeGraph ↔ BloodDB `v0.9.0` Graph-RAG & FFI Wiring (`v2.149.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.149.0`)
- **Context:** `graph_advice/deliver-advice` enforces a `75 ms` hint budget so `read_file` never stalls, but cold `clj-kondo --analysis` builds take seconds and time out to empty hints. With BloodDB `v0.9.0` directed edges, Graph-RAG `context`, and `libblooddb.dylib` FFI (`0.055 ms/call`) now in Theseus, CodeGraph symbols and directed `calls` edges can be persisted in `theseus.bdb` and queried in milliseconds with zero cold-start.

## Decision

1. **Add `src/bb_agent/blood_db_codegraph.clj` (`152` LOC):**
   - `graph->batch-ops`: converts `code-graph` `{:defs :out}` into `cg/v/<id>` documents and `calls` edges (guarding BloodDB's 256-byte physical `@edge` key limit).
   - `sync-graph!`: syncs symbols + edges onto an isolated branch in chunked `batch --atomic` transactions and commits via guarded `merge --json-fields --no-dangling-edges`.
   - `query-context!` & `edges-for`: single-call Graph-RAG context and incoming/outgoing edge queries over in-process `libblooddb.dylib` FFI (with transparent CLI fallback).
2. **Wire cold-timeout fallback into `src/bb_agent/graph_advice.clj`:** When `read_file` advice times out waiting for a cold `clj-kondo` index, fall back to `blood-db-codegraph/query-context!` over `theseus.bdb`.
3. **Expose CLI tasks in `bb.edn`:** `bb blooddb:sync-codegraph` and `bb blooddb:codegraph <query>`.

## Verification

- `bb-agent.blood-db-codegraph-test` + `bb-agent.graph-wiring-test` + `bb-agent.graph-delivery-463b-test`: `0 failures, 0 errors`.
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `433/433` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
- `bb certify` (`v2.149.0`): **`100/100 (Grade A+)`**.
