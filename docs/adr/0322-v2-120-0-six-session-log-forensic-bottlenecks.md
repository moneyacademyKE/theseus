# ADR 0322 — Six Session-Log Forensic Bottlenecks Closed (`v2.120.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.120.0`)
- **Context:** Forensic analysis of `4,054` live tool calls on `2026-12-28` (`415` session files, `155 MB`, `80` recent turns) surfaced six measurable runtime bottlenecks: `job_output` `70.0%` error rate (`56/80`), `72/72` denials logging `:denial/rule nil :denial/category nil`, `repl_eval` `31.9%` error rate (`30/94`), `edit_file` bimodal `44–66s` tail & `17.3%` syntax/edit errors, `spawn_subagent` `8–21.5 min` blocking stalls, and `run_workflow` `600s` tail hangs.

## Decision

Fix all six classes at their architectural seams with 5 new rostered test suites:

1. **`job_output` Lifecycle Cache & Exit-Code Trap (`src/bb_agent/tool/shell_jobs.clj`):** 64-entry LRU `recent-completed-jobs` cache across terminal polls, `kill!`, `Process.onExit`, and pre-prune snapshots; ID aliases (`:job_id`/`:job/id`/`:jobId`); POSIX `trap __theseus_write_rc EXIT` in `run.sh`.
2. **100% Denial Attribution & `job_output` Telemetry (`src/bb_agent/tool.clj`):** `infer-denial-attribution` guarantees non-nil `:denial/rule` and `:denial/category` on every denied tool call; `telemetry-outcome` records normal `job_output` lifecycle states (`:running`, `:done`, `:killed`, `:finished-no-exit-code`) as `:ok` in `usage.edn`.
3. **`repl_eval` Ergonomics (`repl_ops.clj`, `repl.clj`, `repl_retest.clj`):** Normalize `ns/ns` & `ns-a/ns-b` test selectors, fall back to `:code`/`:symbol` when `:ns`/`:file` is omitted, and guard symbol-where-seq-expected paths.
4. **`edit_file` Hints & `:verify/ms` (`src/bb_agent/tool/file_edit.clj`):** Recommend `clj_edit` (`replace_form` / `update_form`) on Clojure/EDN syntax refusals (keeping `"Refused: invalid"` prefix) and measure `verify_cmd` separately as `:verify/ms`.
5. **Wall-Clock Caps (`subagent.clj`, `workflow.clj`):** Hard-enforce `5m` default / `10m` ceiling on `spawn_subagent` and `2m` default / `5m` ceiling on `run_workflow`, clamped to parent `:turn/deadline-ms`.

## Verification

- All 5 targeted test groups PASS (`111` tests / `988` assertions combined).
- `bb lint` (`0/0`), `bb test-roster` (`379/379`, `0` ghosts, `0` run-but-not-required), `bb test:fast` PASS, `bb doctor` (`310` ADRs indexed), `bb certify` **`100/100 (Grade A+)`**.
