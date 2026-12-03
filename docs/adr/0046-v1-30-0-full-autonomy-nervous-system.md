# ADR 0046: Full Autonomy Nervous System — Live Runtime Wiring (`v1.30.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

An audit of `v1.10.0`–`v1.29.0` revealed that while every new capability (`hooks`, `policy`, `rules`, `modes`, `time_travel`, `aci`, `episodic`, `context_budget`, `eval_harness`, `review_queue`, `recipes`, `beads`, `blackboard`, `self_heal`, `certification`, HTML-safe Telegram chunking) had unit tests and CLI/HTTP/chat triggers, only `repo_map` was unconditionally exercised inside the unattended turn loop (`core/run-turn!`, `tool/handle-tool-request`, `orchestrator/run!`, `subagent/run-subagent!`, `telegram_lifecycle/poll-loop!`, `daemon/start!`).

## Decision

1. **Single Mediator Namespace (`src/bb_agent/autonomy_wiring.clj`):**
   - `pre-tool-gate`: Enforces session mode fencing (`:mode-fence`), outbound secret leak firewall (`:secret-firewall`), optional policy profiles (`:policy-deny`), lifecycle `:pre-tool-use` hooks with exit-2 hard blocks & `updatedInput` rewriting (`:hook-block`), `.mdc`/`.md` `forbid:` direction checks (`:direction-forbid`), and lazy per-turn pre-write `time_travel/record-checkpoint!`.
   - `post-tool-pipeline`: Applies ACI semantic compression on verbose outputs (>4000 chars), attaches `:anti-slop/warnings` on written code files, and fires `:post-tool-use` hooks.
   - `tool-handlers`: Registers `beads_task`, `blackboard_ops`, `run_recipe`, and `episodic_memory` natively in `tools/definitions` & `tool/handlers`.
   - `enrich-turn-context` & `on-turn-finished!`: Injects active mode addendum, compiled repo rules, and Ebbinghaus-decayed episodic memory; computes 7-slot Context Budget telemetry; fires `:session-start` / `:stop` hooks; saves secret-scrubbed `.traj.edn` trajectories and distills episodic facts.
2. **Closed-Loop Orchestrator, Subagent, Channel & Daemon Wiring:**
   - `orchestrator.clj`: Defaults `:anti-slop? true`, snapshots pre-phase checkpoints, auto-enqueues a 5-lens `review_queue` packet on completion, and gates `:release` on `certification/certify!`.
   - `subagent.clj`: Acquires/releases `blackboard` TTL exclusive leases and mails `"coordinator"` upon completion.
   - `telegram_delivery.clj` & `telegram_intake.clj`: Default to `tr/split-message-html-safe` for multi-chunk HTML safety.
   - `telegram_lifecycle.clj` & `daemon.clj`: Execute `self_heal/heal! {:apply? true}` and asynchronously resume interrupted `orchestrator` runs at startup.

## Verification

- Red/Green TDD (`bb-agent.full-autonomy-wiring-test`): end-to-end live verification across all 5 runtime seams.
- `bb test:bb-agent` + `bb test:fast` + `e2e.telegram-test` + `e2e.web-test` + `e2e.tool-advertisement-test` + `bb chaos` (30/30) + `bb certify` (100/100 Grade A+).
