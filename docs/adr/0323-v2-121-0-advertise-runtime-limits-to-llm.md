# ADR 0323 — Advertise Enforced Runtime Limits & Caps Directly to the LLM (`v2.121.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.121.0`)
- **Context:** After shipping enforced wall-clock caps (`v2.120.0`), `blood-file-search` 1 MB bounded early-exit (`v2.119.0`), `run_workflow` stdout capture (`v2.119.0`), and the 65% round-budget cliff (`v2.119.0`), `run_workflow`'s tool schema still advertised the stale `max 600000` ms ceiling and `spawn_subagent` omitted its `300s`/`600s` wall-clock cap entirely. Limits the model doesn't know upfront cause wasted timeouts and oversized tasks.

## Decision

1. **Tool Schemas (`tools.clj`, `workspace_tool_schemas.clj`, `tool/blood_schema.clj`):** State exact enforced limits directly in the tool descriptions and parameter docs visible in every mode (`:classic`, `:hybrid`, `:codemode`):
   - `spawn_subagent`: `300s` (5m) default / `600s` (10m) max + explicit `timeout_ms` param + split-into-`<5m`-subtasks guidance.
   - `run_workflow`: `120s` (2m) default / `300s` (5m) max + automatic `:stdout`/`:output` capture.
   - `repl_eval`: `:ns "my.ns-test"` vs `:var "my.ns-test/fn-name"` (never `ns/ns`).
   - `edit_file`: `clj_edit` for Clojure/EDN delimiter imbalance; `:verify/ms` timed separately.
   - `job_output`: last `64` completed/killed/reaped jobs return cached final output.
   - `blood_file_search`: `1 MB` per-file cap, skips `locks`/`releases`/`hourly-release`, early-exits at `limit + 1`.
2. **Turn-0 Prompt Blocks (`workflow_helpers.clj`):** Added a single compact **Runtime Limits** line to `:hybrid` and `:codemode` blocks (including the 65% round-budget cliff and Tier-1 Blood tools).
3. **Mechanical Drift Guard (`test/bb_agent/runtime_limits_advertisement_test.clj`):** Locks schema strings directly against `subagent/default-timeout-ms`, `subagent/max-timeout-ms`, `workflow/default-timeout-ms`, and `workflow/max-timeout-ms`.

## Verification

- `bb-agent.runtime-limits-advertisement-test` PASS (`3` tests / `28` assertions).
- `bb lint` (`0/0`), `bb test-roster` (`381/381`, `0` ghosts), `bb test:fast` PASS, `bb doctor` (`311` ADRs indexed), `bb certify` **`100/100 (Grade A+)`**.
