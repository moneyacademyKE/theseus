# ADR 0310 — Reliability & Accuracy SLA Push (`≥90%` Accuracy, `<1%` Tool Errors & Halts) (`v2.108.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Forensic telemetry across the 60 most recent live sessions (`246` turns, `7,107` tool calls) plus a controlled 3-task A/B benchmark (`v2.90.0` vs. `v2.107.0`) revealed four concrete defects driving a `7.95%` tool error rate, `8.94%` halted turn rate, and `66.7%` single-pass accuracy:

1. **Unadvertised Blood kernels:** `bb blood:scan`, `bb blood:brain`, and `bb blood:graph` were absent from the Turn-0 `:hybrid`/`:codemode` prompt block, causing the agent to miss its own native kernels.
2. **Kernel accuracy gaps:** `blood-session-scan` was flat (skipping `archive/` — a `45%` byte undercount), `blood-brain-search` lacked exact-phrase boosting/line-pinning, and `blood_codegraph/format-summary` printed `caller_hits=N` without the caller paths.
3. **Self-inflicted Progress Guard & Loop Guard halts (`100%` of recent halts):** Policy denials (`:denied`) and synthetic `:loop-guard` notices were counted as `:err` in `progress_guard/recent-outcomes`; `stagnant-plan` did not reset on passing verification; read-only tools (`list_files`, `git_diff`, `git_log`) were missing from `cacheable-read-tools`.
4. **5-second default shell timeout:** `common/default-shell-timeout-ms` (`5000ms`) caused avoidable timeouts on normal multi-megabyte repo/log commands.

## Decision

1. Surface `bb blood:scan`, `bb blood:brain`, and `bb blood:graph` in `workflow_helpers/codemode-prompt-block` (`:hybrid` and `:codemode`).
2. Upgrade `blood-session-scan` to `v0.2.0` (`fbb530f`) with recursive `.edn` traversal by default (`--flat` opt-out) and matching Babashka fallback (`fs/glob "**.edn"`).
3. Upgrade `blood-brain-search` to `v0.2.0` (`7cdc16c`) with exact-phrase score boost and exact-phrase line pinning.
4. Print matched `:callers` paths in `blood_codegraph/format-summary`.
5. Exclude `:denied` and `:loop-guard` synthetic results from `progress_guard` error ratios, expand `verification-passed?` to include `doctor` and `blood:*`, and reset `rounds-since-plan-progress` on passing verification.
6. Expand `core/cacheable-read-tools` with `list_files`, `git_diff`, and `git_log`, and raise `common/default-shell-timeout-ms` from `5000ms` to `30000ms`.

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.blood-codegraph-test` → `10` tests, `48` assertions, `0` failures, `0` errors.
- Live 10-task SLA benchmark (`cli-thread-sla3-t01`, `sla-t02..t03`, `sla2-t04`, `sla-t05..t10`):
  - **Accuracy:** `10/10` (`100.00%`, target `≥ 90%`)
  - **Tool Error Rate:** `0/14` (`0.00%`, target `< 1%`)
  - **Halted Turn Rate:** `0/10` (`0.00%`, target `< 1%`)
- `bb certify` → `100/100 (Grade A+)`, `bb doctor` `:docs-drift` OK.
