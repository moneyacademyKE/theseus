# ADR 0155 — `run_workflow` String-Escape Auto-Healer & Micro-Workflow Batch Nudger (`v1.153.0`)

- **Date:** 2026-12-16
- **Status:** Accepted & Shipped (`v1.153.0`)

## Context

Empirical audit of 53 live turns across Dec 15–16 after `v1.145.0` confirmed mean tool calls/turn dropped **47.8%** (`77.9 -> 40.7`) and median dropped **75%** (`76 -> 19`), with raw `shell` spam eliminated in `:codemode`. Two remaining tool-call burn leaks accounted for the tail (`112–233` calls):

1. **`run_workflow` string-escape parse errors (`72/739` ≈ 10% failure rate):** Models embedding shell/regex snippets in Clojure strings frequently wrote `\.`, `\(`, `\{`, `\}`, `\/`, `\$`, crashing SCI with `Unsupported escape character`.
2. **1-call `run_workflow` wrappers:** Big turns fired 66–99 tiny `run_workflow` calls wrapping a single tool call per round instead of batching 4–8 steps inside one script.

## Decision

1. **Pre-parse string-escape healer (`bb-agent.workflow/heal-invalid-string-escapes`):** Single-pass scanner over `:script` before `sci/eval-string*` that doubles invalid backslash escapes inside normal `"..."` string literals while leaving valid Clojure escapes (`\\`, `\"`, `\n`, `\r`, `\t`, `\b`, `\f`, `\u`, `\0`–`\7`), `#"..."` regex literals, comments, and char literals untouched.
2. **Micro-workflow batch nudger (`bb-agent.tool-efficiency`):** Tracks consecutive `run_workflow` calls whose inner `(:tool-calls + :agent-calls) <= 1`; on the 3rd consecutive 1-call wrapper, emits a concise `:efficiency/hint` steering the model to batch 4–8 steps in one script (resets immediately on any batched workflow with `>= 2` inner calls).

## Verification Receipts

- `autonomous-modes-parallel-delight-test`: `7` tests / `46` assertions (`0` failures)
- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb certify`: **100/100 (Grade A+)**, Certified: YES, **220/220 chaos probes** (`exit=0`)
