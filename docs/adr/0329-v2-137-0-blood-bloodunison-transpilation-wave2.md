# ADR 0329 — Babashka → Blood & BloodUnison Transpilation Wave 2 (`v2.137.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.137.0`)
- **Context:** Following Wave 1 (`v2.136.0`, ADR 0328), Wave 2 extends both tracks: native Blood `0.0.28` for the multi-file RSI receipt window scanner (`81,651` JSONL rows across `14` windows) and warm persistent BloodUnison (`--json` NDJSON) for the core deterministic guardrail, progress/compression, routing, and taste-recall policy algebras.

## Decision

Ship Wave 2 via a 4-worker parallel swarm with 100% parity tests, `sup/live` explicit live gates, deterministic content-addressed `:hash` receipts, and graceful Babashka fallback:

1. **`blood-rsi-evidence` (`/Users/moe/blood-rsi-evidence` `fe9b234`, `8/8` VM tests):**
   - Installed `/Users/moe/.local/bin/blood-rsi-evidence`; wired via `src/bb_agent/blood_rsi_evidence.clj` into `src/bb_agent/rsi_evidence.clj` (`collect!`, `activation-report`, `activation-series`).
   - **Measured speedup (`/Users/moe/theseus/state/receipts`, `18 MB`, `81,651` rows across `14` windows):** **`1,061.7 ms` → `61.8 ms`** (`79.7 ms` cold) — **`12.1×–17.2×` faster**, 100% deep equality across all 14 windows.
2. **BloodUnison Guardrail Policies (`resources/bloodunison/doom_loop.bu` `211` LOC + `tool_repeat.bu` `192` LOC + `src/bb_agent/blood_unison_guards.clj`):**
   - Deterministic hashes (`dl-decide` `653452f4…`, `tr-decide` `332e6e5c…`), **`1.373 ms` median** warm eval, 100% parity with `doom_loop.clj` and `tool_repeat.clj`.
3. **BloodUnison Progress & Compression Policies (`resources/bloodunison/progress_guard.bu` `197` LOC + `compression_budget.bu` `151` LOC + `src/bb_agent/blood_unison_progress.clj`):**
   - Deterministic hashes (`pg-decide-verdict` `bbebfa44…`, `comp-evaluate-budget` `b20ae7db…`), **`2.157 ms` median** (`0.810 ms` min) warm eval, 100% parity with `progress_guard.clj` and `compression_budget.clj`.
4. **BloodUnison Routing & Taste Recall Policies (`resources/bloodunison/routing_policy.bu` `249` LOC + `taste_recall.bu` `387` LOC + `src/bb_agent/blood_unison_routing.clj`):**
   - Deterministic hashes (`rp-retry-decision` `53cc605e…`, `tr-rank-outputs` `2973d79c…`), 100% parity with `fallback.clj`, `retry.clj`, `error_classifier.clj`, and `taste_recall.clj`.

## Verification

- All 4 new suites rostered in `test/bb_agent/unit_runner.clj` (`416/416`, `0` never-run, `0` ghost).
- `bb lint`: exit `0` (`errors: 0, warnings: 0`).
- `bb test:bb-agent`: exit `0` (`0` failures, `0` errors).
- `bb doctor`: `:docs-drift` `[OK]` (`317` ADRs).
- `bb certify`: **`100/100 (Grade A+)`**.
