# ADR 0138: Retire Legacy Goal Runner & Unify Plan Engine v2 Wiring (`v1.127.0`)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Release:** `v1.127.0`
- **Supersedes (runtime dispatch):** Legacy detached Goal Runner dispatch (`launch_goal`, `:build-goal` auto-hijack, Telegram `/goal` detached launch, boot `goal-bridge/recover-interrupted!`)
- **Builds on:** ADR `0136` (`v1.125.0`), ADR `0137` (`v1.126.0`)

## Context

With `v1.125.0` and `v1.126.0`, normal chat turns gained full Goal-Runner parity via **Plan Engine v2** (`bb-agent.plan` + `bb-agent.core` + `bb-agent.telegram-flow`):
- Live in-place Telegram Plan Card (`📋`/`✅`, `☑️`/`⏳`/`⬜`/`⏭️`, inline step elapsed timing)
- Mechanical Completion Gate (blocks premature finalization while steps remain incomplete)
- Per-step shadow-git checkpoint & auto-rollback on failing `verify_cmd`
- Automatic model escalation (`@infered-tier` → `"strong"` / `:plan/escalation-model`) after repeated step failures (`:fail-count >= 2`)
- Step DAG dependencies (`:depends-on`), whole-plan `verify_all_cmd` acceptance gate, adaptive `skip`/`add_step`, automatic archiving (`state/plans/archive/`), and `bb plan` CLI
- Post-restart auto-resume primitives (`resumable-plans`, `record-resume!`, `resume-prompt`, bounded by `:max-resumes 3`)

However, a full codebase wiring audit revealed **seven live wires still pointing at the retired Goal Runner** and **four Plan Engine v2 seams not yet connected to live channels**:

1. `telegram_intake/chat-command` silently hijacked build-verb messages into `:build-goal` → detached `goal_bridge`.
2. `tools/definitions` still advertised `launch_goal` to the LLM on every turn.
3. `/goal <spec>` and `/goals` in Telegram and Web Deck still dispatched to `goal_bridge` / `goal-progress`.
4. `bot_commands.clj` still registered `/goal` and `/goals` instead of `/plan`.
5. `telegram_lifecycle.clj` boot still called `goal-bridge/recover-interrupted!` instead of scanning `plan/resumable-plans`.
6. `web_data.clj` and `web.clj` exposed `/api/goals` (`:goals`) with zero visibility into `state/plans/` (`:plans` / `/api/plans`).
7. `doctor.clj` checked legacy `goals/` graveyard health (`check-goal-health`) with no `check-plan-health` for `state/plans/`, and brainfiles (`goal-methodology.md`, `task-plane.md`, `execution-discipline.md`, `boot-and-self-maintenance.md`) + `AGENTS.md` still documented the dual control plane.

## Rich Hickey Gap Analysis

### Feature-Set Comparison

| Capability | Status Quo (Dual Planes) | Hard Delete `goal/*` | **Unified Retirement + Plan v2 Wiring (Chosen)** |
|---|---|---|---|
| Build-verb chat prompts | Hijacked to detached `goal_bridge` | Normal turn | Normal turn with Plan Engine v2 (zero hijack) |
| `/goal <task>` muscle memory | Launches legacy detached goal | Hard error / broken | Seamless rewrite → planned normal turn (`plan` tool) |
| `/plan`, `/plans`, `/goals` | `/goals` shows legacy dir; no `/plan` | No legacy alias | Unified `/plan [active\|archive\|clear]` (`/goals` aliased) |
| LLM tool surface | `launch_goal` competes with `plan` | Removed | `launch_goal` unadvertised + fail-closed redirect to `plan` |
| Boot auto-resume | `goal-bridge/recover-interrupted!` | Removed | `plan/resumable-plans` deduplicated with `pending-turns` |
| Web Deck visibility | `/api/goals` only | Breaks existing UI tabs | Adds `/api/plans` + `:plans` in snapshot; keeps read-only history |
| Historical `goals/` artifacts & tests | Live | Deleted / breaks historical inspection | Historical `goals/` logs & read-only tools remain inspectable |
| Brainfiles & `AGENTS.md` | Dual-plane doctrine | Manual cleanup | Single execution spine: **Plan Engine v2 + Beads** |

### Complexity vs. Utility Matrix

| Option | Complexity Added | Complexity Deleted | Utility | Verdict |
|---|---|---|---|---|
| Status Quo (Dual Planes) | High (two runners, two card formats, competing hijacks) | None | Low (confuses agents & users) | Reject |
| Hard Delete `src/bb_agent/goal/*` | Medium (breaks historical `goals/` inspection, `coordinates_test`, `e2e` archives) | High | Medium | Reject (premature destruction) |
| **Unified Retirement + Plan v2 Wiring** | **Low** (wire existing `plan` primitives to boot, Telegram, Web, Doctor) | **High** (eliminates `:build-goal` hijack, `launch_goal` tool, dual-plane cognitive load) | **Very High** | **Adopt** |

### Trade-offs & Recommendation

- **Weighted analysis (Power 40% / Speed 20% / Simplicity 30% / Safety 10%):** Unified Retirement + Plan v2 Wiring scores highest because it **immediately eliminates every active runtime path to the legacy goal runner** while preserving read-only inspection of historical `<home>/goals/*` workspaces and wiring the final mile of Plan Engine v2 (boot auto-resume, `/plan` Telegram command, `/api/plans` Web Deck snapshot, `doctor/check-plan-health`).
- **One control plane:** Multi-step execution = **Plan Engine v2** (`plan` tool); repo-level durable work graph = **Beads** (`beads_task`).

## Decision

1. **Retire active Goal Runner dispatch:**
   - Remove `:build-goal` auto-hijack from `bb-agent.telegram-intake/chat-command`.
   - Remove `launch_goal` from `bb-agent.tools/definitions`; make `bb-agent.tool.goal` fail-closed with a clear error pointing to `plan` + `beads_task`.
   - Convert `/goal <task>` in Telegram (`telegram_intake.clj`) and Web Deck (`web_turn.clj`) via `goal-command->plan-prompt` so it runs as a normal turn instructed to use Plan Engine v2; bare `/goal` explains retirement and points to `/plan`.
   - Mark `bb goal` in `bb.edn` as `[RETIRED]`.
2. **Complete Plan Engine v2 wiring:**
   - Add `/plan` (with `archive`, `clear`, `show`) in `telegram_intake.clj`, alias `/plans` and `/goals` to it, and replace `goal`/`goals` in `bot_commands.clj` with `plan`.
   - Wire `plan/resumable-plans` into `telegram_lifecycle.clj` boot (deduplicated against `pending-turns/recoverable`, parsing Telegram `[chat-id thread-id]` lanes, calling `plan/record-resume!` + `plan/resume-prompt`, bounded by `:max-resumes 3`), retiring `goal-bridge/recover-interrupted!` from boot.
   - Wire `web_data/plan-rows` into `web/snapshot` (`:plans`) and `GET /api/plans` in `web.clj`.
   - Add `doctor/check-plan-health` for `state/plans/`.
3. **Update Doctrine:**
   - Update `brain/knowledge/goal-methodology.md`, `brain/knowledge/task-plane.md`, `brain/knowledge/execution-discipline.md`, `brain/knowledge/boot-and-self-maintenance.md`, and repo `AGENTS.md` (Rule 24).

## Consequences

- Every chat prompt — including build-verb prompts and `/goal <task>` — now flows through one unified loop (`core/run-turn!` + Plan Engine v2 + Beads).
- Interrupted plans survive Telegram poller restarts automatically without double-resuming alongside `pending-turns`.
- Zero new dependencies; `src/bb_agent/plan.clj` stays `< 500` LOC.
