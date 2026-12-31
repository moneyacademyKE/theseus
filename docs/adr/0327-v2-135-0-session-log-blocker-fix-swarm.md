# ADR 0327 — Session-Log Blocker Fix Swarm (`v2.135.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.135.0`)
- **Context:** Forensic analysis of `4,000` rolling `usage.edn` calls (`2026-12-30T15:18Z..2026-12-31T05:54Z`) and `223` Telegram turns (`487` session files, `160.29 MB`) surfaced four concrete friction classes after `v2.119.0–v2.121.0`:
  1. `run_workflow` failures from `run-ns-tests` failing to locate unloaded `bb-agent.*-test` namespaces (and pinned SCI thread-local ctx), `Thread/sleep` resolution errors, and prompt/SDK leakage of `telegram_send_file` on chat-unbound turns (`4/4` `0 ms` failures).
  2. `:repl-gate/unverified` causing `35/69` (`50.7%`) of all denials, including scratch/probe scripts (`/tmp/*.bb`, `scripts/probe*.clj`), opaque denial text without an unlock snippet, and a batched top-level exempt `:path` bypass.
  3. `edit_file` batch failures (`11×`) from missing/aliased `:path` keys (`:file_path`, `:filepath`, `:target`, or outer `:path` not propagated to `:files` items carrying `:edits`/`:old_text`).
  4. `job_output` blocking the full `30s` wait window on every call (`34/34`, `p50=30,006ms`) even after new `stdout`/`stderr` bytes arrived.

## Decision

Land a 4-worker disjoint fix swarm plus the `workflow.clj` `chat-unbound?` SDK gate as **`v2.135.0`**:
1. **Workflow SCI ergonomics (`workflow_helpers.clj`, `workflow.clj`):** Add `ensure-cwd-classpath!`, `require-test-ns!` (`load-file` fallback), and `run-in-host-ctx!` (fresh daemon `Thread.` to escape pinned SCI ctx) for `run-ns-tests`; add bounded `(sleep-ms ms)` (`0..5000` ms) and single-shot `Thread/sleep` hints; gate `t/*` (`t/list`, `t/search`, `t/help`, `t/telegram-send-file`) on `(not (tools/chat-unbound? cfg nm))`; scope Code Mode prompts to live Telegram chat/topic only with `t/write-file` fallback.
2. **REPL gate ergonomics (`repl.clj`, `tool.clj`):** Add `scratch-or-probe-clojure-file?` exemption (`/tmp`, `/private/tmp`, `state/tmp`, `scratch`, `scripts/probe*`) while keeping production `src/` strictly gated (and closing the batched top-level exempt `:path` bypass); add exact `repl_eval` unlock hint on denial; extend `:workflow/inner-calls` `:repl/evals` crediting to `run-ns-tests` and `verify-changed!`.
3. **Batch edit path normalization (`tool/file_edit.clj`):** Add `extract-path` across `:path`/`:file`/`:file_path`/`:filepath`/`:target` (and string equivalents), propagate outer `:path` into `:files` items (`:old_text`/`:new_text`, `:edits`, `:content`/`:text`), and emit actionable expected-shape errors when `:path` is missing.
4. **Early `job_output` wakeup (`tool/shell_jobs.clj`):** Track combined `stdout.log` + `stderr.log` byte length and wake early with a `250 ms` coalesce window (`:woke_on_output? true`) unless `:wait_for_exit` is truthy.

## Verification

- `bb lint`: exit `0` (`errors: 0, warnings: 0`).
- `bb test:bb-agent`: exit `0` (`Ran 2201 tests containing 14234 assertions. 0 failures, 0 errors.`).
- `bb test-roster`: exit `0` (`408/408`, `never-run: 0`, `ghost: 0`).
- `bb certify`: exit `0` (`100/100 Grade A+`).
- **Known pre-existing failure (outside swarm scope, NOT modified):** `bb test` stopped at `e2e.history-test` (`5 failures, 1 errors`) because `core.clj:630` injects `## TURN-0 PREFETCH` by default (since `v2.79.0`), which `history_test.clj`'s `conversation` filter does not strip.
- **Sibling doors noted (not absorbed):** `workflow_kit.clj` `test-file-fn` still runs `require`/`run-tests` inside SCI (follow-up to reuse `run-in-host-ctx!`), `tools.clj` `chat-binding` accepts `:telegram/chat-id` without `:telegram/send-context`, and four brain docs mandate `telegram_send_file` without gating on live Telegram turns.
