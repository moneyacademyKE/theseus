# ADR 0335 — Remove Usage Monitoring as a Nongoal (`v2.147.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.147.0`)
- **Context:** Per owner directive, usage monitoring is a nongoal. Recording every turn and tool call into `state/usage.edn`, indexing it into `state/usage-index.db` via `src/bb_agent/store.clj`, compacting it in `self_heal.clj`, and reporting it in `doctor.clj`, `stats.clj`, `cli.clj`, and `/usage` added hot-path I/O, disk bloat (`28+ MB` across `usage.edn` + `usage-archive.edn*`), and maintenance surface for zero operator value.

## Decision

1. **Remove all live `usage.edn` writes and maintenance hooks:**
   - Removed `(usage/append-event! ...)` from `src/bb_agent/core.clj`.
   - Removed `(usage/tool-event! ...)` from `src/bb_agent/tool.clj`.
   - Removed `(usage/flush-pending!)` from `src/bb_agent/telegram_lifecycle.clj` and `(usage/compact-usage-file!)` from `src/bb_agent/self_heal.clj`.
2. **Delete the SQLite usage-index store and tasks:** Deleted `src/bb_agent/store.clj` and `test/e2e/store_test.clj`; removed `usage:index`, `usage:query`, `stats:slow`, `stats:fast`, and `test:e2e:store` from `bb.edn`.
3. **Retire operator usage surfaces:** Removed `:usage-store` and `check-usage-bloat` from `doctor.clj`, stripped usage reporting from `stats.clj` (keeping outbox + turn-speed scorecard), and updated `/usage` (`telegram_intake.clj`) and `bb usage` (`cli.clj`) to report removal.
4. **Clean live state:** Removed `state/usage.edn`, `state/usage-index.db`, `state/usage-archive.edn`, and `state/usage-archive.edn.jsonl`.

## Verification

- `bb lint`: `errors: 0, warnings: 0`.
- `e2e.doctor-test`, `e2e.telegram-commands-test`, `e2e.ops-stats-test`, `bb-agent.self-heal-test`, `bb-agent.blood-fastpath-wiring-test`: `0 failures, 0 errors`.
- `bb certify` (`v2.147.0`): `100/100 (Grade A+)`.
