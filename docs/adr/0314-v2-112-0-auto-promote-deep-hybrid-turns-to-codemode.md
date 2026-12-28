# ADR 0314 — Auto-Promote Deep `:hybrid` Turns to `:codemode` After Round 6 (`v2.112.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Live deployments run with `:tools/mode :hybrid` in `config.edn`. Because `core.clj`'s `promote-hybrid?` predicate checked `(= :classic cur-tools-mode)`, `:hybrid` turns could never auto-promote into `:codemode`, causing long 15–44 tool-call build turns (e.g., Telegram topic `2109`) to run 30+ raw `shell` / `read_file` / `edit_file` calls with zero `run_workflow` batching.

## Decision

Allow `promote-hybrid?` to fire from `#{:classic :hybrid}`:
- `:classic` keeps its existing 3-round default threshold.
- `:hybrid` promotes to `:codemode` after 6 rounds (overridable via `:tools/auto-hybrid-after-rounds`), keeping 1–5 round tasks on the fast direct workhorse path while switching deep multi-step marathons into Turbo Code Mode (`🧩 codemode`).

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.autonomous-modes-parallel-delight-test` → PASS (`0` failures, `0` errors).
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
