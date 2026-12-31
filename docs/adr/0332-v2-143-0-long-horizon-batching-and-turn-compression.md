# ADR 0332 — Long-Horizon Batching & Turn Compression Across `search`, `write_file`, `repl_eval`, and `plan` (`v2.143.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.143.0`)
- **Context:** Forensic telemetry (`223` Telegram turns, `4,000` `usage.edn` calls) showed median `18` / p90 `53` tool calls per turn and `506.2s` median / `1,233.6s` p90 turn durations. While `shell`, `read_file`, `edit_file`, and `clj_edit` already supported batching, four other high-volume tools (`repl_eval` `555` calls, `write_file` `271`, `plan` `123`, `search`) still forced one-item-per-round loops.

## Decision

Close all four remaining single-item batching gaps in one 4-worker parallel swarm and advertise every new batch parameter directly in the LLM tool schemas:

1. **`search` parallel multi-query batching (`src/bb_agent/tool/file_search.clj`, `workspace_tool_schemas.clj`):** Accept up to `12` `:queries` / `:patterns` (strings or per-query option maps) executed in parallel via `future` on JDK 25 virtual threads, returning `{:batch? true :count N :total-matches M :results [...]}` with bounded per-query slices (`max_results` capped at 25 by default when batched).
2. **`write_file` multi-file batching + single `:verify_cmd` (`src/bb_agent/tool/file_io.clj`, `workspace_tool_schemas.clj`):** Accept up to `12` `:files` items (normalizing `:path`/`:file`/`:file_path`/`:filepath` and `:content`/`:text`), delegating every entry through full protected-path, `edamame` parse, and read-before-overwrite guards, and running `:verify_cmd` once after all files land.
3. **`repl_eval` `:codes` + `:batch` + `write_file` `:repl-gate` parity (`src/bb_agent/repl.clj`, `tools.clj`):** Accept up to `12` sequential `:codes` strings or `:batch` action maps (e.g. `reload` → `eval` → `test`) in ONE round-trip preserving sticky nREPL state (`:fail_fast` default `true`); extend `repl-gate-blocked?` to inspect every item in `write_file {:files [...]}` so batching cannot bypass `:repl-gate`.
4. **`plan` `advance` & `batch_update` (`src/bb_agent/plan.clj`, `tools.clj`):** `advance` completes the active step and immediately starts the next ready DAG step in ONE atomic save + ONE Plan Card update; `batch_update` applies up to `12` validated step transitions atomically in one save + one card update.

## Verification

- All 4 new test suites rostered in `test/bb_agent/unit_runner.clj` (`never-run: 0`, `ghost: 0`).
- Combined batching & regression suites (`file-search-batch-test`, `file-write-batch-test`, `repl-batch-test`, `plan-batch-test`, `tool-advertisement-test`, `test-support-live-test`) green (`0` failures, `0` errors).
- `bb lint` (`0/0`), `bb doctor` `:docs-drift` `[OK]` (`320` ADRs), `bb certify` **`100/100 (Grade A+)`**.
