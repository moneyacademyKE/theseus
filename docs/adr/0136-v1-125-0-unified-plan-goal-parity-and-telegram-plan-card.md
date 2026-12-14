# ADR 0136 — Goal-Runner Parity Inside Normal Prompts: Live Telegram Plan Card, Mechanical Completion Gate, Per-Step Rollback & Stall Escalation (`v1.125.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.125.0`
- **Benchmark Bar:** OpenCrabs live Telegram plan card + Axiom Goal Runner mechanical verification/rollback/escalation (`AGENTS.md` Rules 20, 22)

---

## 1. Problem Statement

The Goal Runner post-mortem (`55 workspaces, 12 fulfilled, 0 landed, 16 blind`) showed that maintaining a separate `goals/<slug>/project.edn` + `act.sh` authoring runtime adds heavy failure modes while only providing four capabilities missing from normal chat prompts:
1. Visible live checklist progress (like OpenCrabs' in-place Telegram plan card: `✅ Title` / `☑️ step` / `Plan completed and archived.`).
2. Mechanical "done" gating (preventing the LLM from declaring victory while plan steps remain incomplete or unverified).
3. Per-step checkpoint & automatic rollback when `verify_cmd` fails.
4. Stall-triggered escalation when a step fails verification repeatedly.

Theseus already owns `bb-agent.plan` (with `verify_cmd`), `bb-agent.time-travel` (shadow-git checkpoints/rollback), and `bb-agent.telegram-flow` (in-place Telegram HTML editing) — they simply were not composed into one execution seam.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Live Plan Card) | Theseus Goal Runner (`bb goal`) | Normal Prompt (`v1.124.0`) | Unified Plan Prompt (`v1.125.0`) |
| :--- | :--- | :--- | :--- | :--- |
| **Live in-place Telegram checklist card** | Yes (`✅ Title` / `☑️ steps` / `Plan completed and archived.`) | Watcher text notices only | No (silent `state/plans/<sid>.edn`) | Yes — dedicated in-place HTML card via `:plan/update` in `telegram-flow/flow-emit` |
| **Auto-archive on last step complete** | Yes | Ledger halt | Stayed `:active` forever | Last `:done` step auto-transitions `:status :completed` (archived) |
| **Mechanical completion gate** | No | External `project.edn` predicates | Optional `verify_cmd`, LLM could stop early | `core/run-turn!` checks `plan/incomplete-steps` before finalizing and nudges to finish/verify |
| **Per-step checkpoint & auto-rollback** | No | Git tag rollback | Pre-turn checkpoint only, manual undo | `plan start` records `time-travel` checkpoint; `plan complete` with failing `verify_cmd` + `rollback_on_fail` auto-rolls back |
| **Stall-triggered escalation signal** | No | Escalation rungs | None | Tracks per-step `:fail-count`; at `>= 2` failures emits `:plan/escalate` + `:escalate-recommended? true` |
| **Upfront authoring overhead** | Zero | High (`project.edn` + `act.sh` + git init) | Zero | **Zero** |

### 2.2 Benefits & Tradeoffs

| Design Choice | Benefit | Tradeoff / Risk | Mitigation |
| :--- | :--- | :--- | :--- |
| **Compose existing `plan.clj` + `time_travel.clj` + `telegram_flow.clj` (0 new deps, 0 new daemon)** | Deletes need for a parallel Goal Runner for ~95% of real tasks | Adds ~90 LOC to `plan.clj` + ~30 LOC to `telegram_flow.clj` | Pure HTML renderer (`render-plan-card-html`), fail-open Telegram card upserts (never kills turn) |
| **Single-shot Completion Gate in `core/run-turn!`** | Stops premature victory declarations when active plan steps are unfinished | Must not infinite-loop if user/model genuinely pivots | Reuses `(zero? execute-nudges)` cap (fires at most once per turn; opt-out via `:plan/completion-gate? false` or `plan clear`) |
| **Opt-in `rollback_on_fail` (or `:plan/auto-rollback? true`) on `plan complete`** | Safe automatic revert on broken edits without surprising manual debugging sessions | Requires `:cwd` to be a git repo | Gracefully no-ops if `:cwd` is not a git repo or no checkpoint was recorded |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Complexity | Runtime Overhead | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- |
| **A. Keep building Goal Runner v2** | High (separate authoring, watcher, workspace GC) | High | Medium | **Reject** — duplicates turn loop |
| **B. Fold all 4 Goal-Runner primitives into `plan.clj` + `core.clj` + `telegram_flow.clj`** | **Low (~120 LOC across 3 existing modules, 0 new deps)** | **Sub-millisecond** | **Very High** | **Adopt (`v1.125.0`)** |

---

## 3. Architecture & Live Wiring

1. `src/bb_agent/plan.clj`:
   - Auto-archive plan (`:status :completed`) when all steps are `:done`.
   - Pure `render-plan-card-html [plan]`, `incomplete-steps [session-id]`, `completion-gate-nudge [session-id]`.
   - Per-step `:checkpoint-id` on `start-step!` (when `:cwd` is a git repo + `:auto-checkpoint?`), `:fail-count` increment + `:escalate-recommended?` at `>= 2` failures + optional `time-travel/rollback!` on `verify_cmd` failure in `complete-step!`.
   - Emit `{:status :plan/update :plan p}` (and `{:status :plan/escalate ...}`) via `(:status/emit cfg)` in `run-plan-tool`.
2. `src/bb_agent/telegram_flow.clj`:
   - Handle `:plan/update` in `flow-emit`, creating/editing a dedicated in-place Telegram HTML plan card (`:plan-msg-id`).
3. `src/bb_agent/core.clj`:
   - Wire `plan/incomplete-steps` + `plan/completion-gate-nudge` into `run-turn!`'s final-reply gate (bounded by `execute-nudges`).
4. `src/bb_agent/tools.clj`:
   - Document `rollback_on_fail` on `plan` tool schema.
5. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **206 → 208 probes**.
