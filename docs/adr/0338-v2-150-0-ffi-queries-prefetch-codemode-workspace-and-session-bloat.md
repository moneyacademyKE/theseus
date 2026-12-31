# ADR 0338 — FFI BloodDB Queries, Prefetch/Code Mode Graph-RAG, Boot Auto-Sync, Workspace `(str nil)` Fix & Session Bloat (`v2.150.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.150.0`)
- **Context:** Forensic review after `v2.149.0` identified six high-signal fixes: (1) `blood_db_query.clj` still forked CLI subprocesses instead of using `blood_db_ffi/exec!`, (2) `prefetch.clj` and Code Mode lacked BloodDB Graph-RAG access, (3) daemon boot did not refresh `theseus.bdb`'s CodeGraph, (4) `workspace/repo-from-path` returned `(str nil)` → `""` for non-git workspaces, breaking `bb agent --thread` resume (`2` failing tests in `e2e.cli-agent-test`), (5) `self_heal/compact-bloated-sessions!` skipped `> 2 MB` sessions with `<= 5` giant turns (`3` live files up to `4.4 MB`), and (6) 2 redundant nested `str` lint infos in BloodDB modules.

## Decision

1. **FFI acceleration (`src/bb_agent/blood_db_query.clj`):** Route `context!`, `search`, `blame`, and `review!` through `blood_db_ffi/exec!` (`libblooddb.dylib`, `0.055–0.095 ms/call`) with automatic `:cli` fallback and `:bin` override support.
2. **Prefetch, Code Mode & Boot Auto-Sync (`src/bb_agent/prefetch.clj`, `blood_codemode.clj`, `telegram_lifecycle.clj`):** Add BloodDB CodeGraph fallback to `prefetch`, expose `blooddb-context!`, `blooddb-blame`, and `codegraph-context!` in `run_workflow`, and chain `blood-db-codegraph/sync-graph!` in the daemon boot warm-up future.
3. **Workspace `(str nil)` defect class (`src/bb_agent/workspace.clj`, `cli_agent.clj`):** Use `some->` in `repo-from-path`, preserve explicit non-git `:cwd`, fix `(fs/path home "theseus")`, and treat blank `saved-cwd` in pre-existing metadata as absent.
4. **Session bloat compaction (`src/bb_agent/self_heal.clj`):** Lower `keep-full` to `1` for session files `> 2 MB` so a handful of massive turns cannot pin `:session-bloat` permanently.
5. **Lint hygiene (`src/bb_agent/blood_db.clj`, `blood_db_codegraph.clj`):** Remove 2 redundant nested `str` calls.

## Verification

- `bb-agent.blood-db-query-test`, `bb-agent.blood-db-prefetch-codemode-test`, `bb-agent.blood-codemode-test`, `bb-agent.self-heal-test`, `e2e.cli-agent-test` (`11/11`, `95` assertions): `0 failures, 0 errors`.
- Live session compaction: `compacted: 3` (`4.4M → 1.4M`, all hot session files `<= 2 MB`).
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `434/434` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
- `bb certify` (`v2.150.0`): **`100/100 (Grade A+)`**.
