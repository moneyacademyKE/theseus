# ADR 0298 — Wave 7: REPL History CLI Wiring, Sync Surfaces, Latency Watch & `docs/INDEX.md` (`v2.96.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.96.0`

## Context

`v2.95.0` shipped `blood_bankai_sync.clj` and `blood_repl_history.clj` as tested modules, but operators could not yet reach them from `bb blood:repl`, Code Mode, `/blood` chat, or a standalone CLI. The hybrid layer also lacked a latency drift / missing-binary regression watcher, and `docs/INDEX.md` still ended at ADR `0290`.

## Decision

Built via a 6-worker max-parallel **`theseus v2.95.0`** swarm with 100% disjoint file ownership:

1. **REPL history CLI wiring (`bb.edn`, `test/bb_agent/blood_repl_cli_test.clj`):** Wired `bb-agent.blood-repl-history` into `bb blood:repl` with `BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION` overrides, startup session loading, interactive history append, session persistence, and `:history` / `:save` commands (fixed `'blood:repl` symbol-key lookup in the test).
2. **Code Mode sync helpers (`src/bb_agent/blood_codemode.clj`, `test/bb_agent/blood_codemode_sync_test.clj`, `test/bb_agent/blood_codemode_test.clj`):** Added `bbk-sync-plan` and `bbk-sync!` wrapped in `safely`, registered via `helper-entries` so `helpers-doc` and `bindings-map` stay single-source.
3. **Chat `/blood sync [--apply]` (`src/bb_agent/blood_chat.clj`, `test/bb_agent/blood_chat_sync_test.clj`):** Added `/blood sync [--apply]` defaulting to `:dry-run? true`, with phone-readable counts and graceful `:binary-missing` / exception prose.
4. **Standalone read-only sync CLI (`src/bb_agent/blood_sync_cli.clj`, `test/bb_agent/blood_sync_cli_test.clj`):** Pure-args CLI (`--beads-file`, `--apply`, `--limit`, `--help`) with read-only EDN loading and testable exit-code return from `-main` (caught and fixed an inverted `--limit` guard).
5. **Latency drift & missing-binary watcher (`src/bb_agent/blood_health_watch.clj`, `test/bb_agent/blood_health_watch_test.clj`):** Compares `blood_bench` reports against an atomically persisted EDN baseline (`default-regression-pct` `25.0`), surfacing `:regressions`, `:missing`, and `:improved`.
6. **Index refresh (`docs/INDEX.md`):** Indexed ADRs `0293`–`0297` and `docs/BLOOD_HYBRID.md` (verified zero broken links); listed `0291`/`0292` unlinked with an explicit note that their files are not yet on disk.

## Verification

- `bb lint` across all modified/new Wave 7 files → `errors: 0, warnings: 0`, exit `0`.
- `bb-agent.blood-repl-cli-test` + `blood-codemode-test` + `blood-codemode-sync-test` + `blood-chat-test` + `blood-chat-sync-test` + `blood-sync-cli-test` + `blood-health-watch-test` + `blood-hybrid-e2e-test` → `151` tests, `728` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.96.0`.
