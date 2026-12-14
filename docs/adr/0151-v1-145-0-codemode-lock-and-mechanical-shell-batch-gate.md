# ADR 0151 — CodeMode `discover_tools` Lock & Mechanical Shell-Batch Gate (`v1.145.0`)

- **Date:** 2026-12-14
- **Status:** Accepted & Shipped (`v1.145.0`)

## Context

Empirical audit of live production sessions after `v1.140.0` (autonomous pure `:codemode` promotion + streak-2 `shell` nudger) showed a real **25.4%** drop in mean tool calls/turn (`97.6 -> 72.8`; `rsi-report-daily` dropped `121.8 -> 59`, `-52%`), and `single-command shell` share fell `60.6% -> 33.5%`. However, large turns (`topic-799 #1`: `140` calls; `topic-757 #5`: `206` calls) still burned `53–78` single-command `shell` calls due to two concrete escape hatches:

1. **`discover_tools` jailbreak:** After round 3 auto-promoted a turn to pure `:codemode` (hiding `shell`), the model immediately called `discover_tools {:query "shell execute cmd..."}` on the next round, re-exposing raw `shell` for the rest of the turn.
2. **Advisory-only `shell` nudges:** The model ignored 25 `:efficiency/hint` nudges in a single turn (`shell {:commands [...]}` used on only `1/245` post-change `shell` calls), and interleaving `read_file` reset consecutive streaks.

## Decision

Close both escape hatches mechanically at the dispatch seam:

1. **CodeMode Lock (`bb-agent.tools`, `bb-agent.tool`, `bb-agent.core`):**
   - `tools/codemode-locked-tools` (`#{"shell" "bb_eval"}`) stay inside `run_workflow` (`t/*`) whenever `:tools/mode :codemode` is active (unless `:tools/codemode-allow-raw-shell? true`).
   - `tools/deferred-definitions` and `tools/active-definitions` never advertise or re-unlock locked tools in `:codemode`; `core/run-turn!` strips them from `discovered-tools*` on auto-promotion.
   - `tool/handle-tool-request` refuses top-level `shell`/`bb_eval` in `:codemode` with `:status :denied`, `:denial/source :codemode-lock`, and actionable redirection to `run_workflow`. Inner `run_workflow` calls (`:workflow/depth > 0`) are never blocked.
2. **Mechanical Shell-Batch Gate (`bb-agent.tool-efficiency`, `bb-agent.tool`):**
   - Per-session `single-shell-counts` tracks executed single-command `shell` calls across interleaved tool calls (resetting ONLY on `shell {:commands [...]}` or `run_workflow`).
   - After `4` single-command `shell` calls without batching (configurable via `:tools/shell-batch-enforce-after`, opt-out `:tools/shell-batch-enforce? false`), further top-level single-command `shell` calls are denied with `:status :denied`, `:denial/source :shell-batch-gate`. Never blocks `:background true` or inner `run_workflow` calls (`:workflow/depth > 0`). Passing `shell {:commands [...]}` (even a 1-item vector) or `run_workflow` immediately resets the gate.

## Verification Receipts

- Red/Green TDD (`autonomous-modes-parallel-delight-test`): `6` tests / `37` assertions (`0` failures, `0` errors) — confirmed `11` red failures before implementation, `0` after.
- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb certify`: **100/100 (Grade A+)**, Certified: YES, **220/220 chaos probes** (`exit=0`)
