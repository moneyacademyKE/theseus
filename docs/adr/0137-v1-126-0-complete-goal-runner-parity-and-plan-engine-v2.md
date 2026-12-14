# ADR 0137 — Complete Goal-Runner Parity & Unified Plan Engine v2: Auto-Resume, Live Model Escalation, Step DAG, Whole-Plan Verification, Timing, Skip/Add-Step & Plan Archive (`v1.126.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.126.0`
- **Benchmark Bar:** OpenCrabs + Axiom Goal Runner (`AGENTS.md` Rules 20, 22)

---

## 1. Problem Statement

`v1.125.0` closed ~85% of Goal Runner parity inside normal prompts (live Telegram Plan Card, Completion Gate, per-step checkpoint/rollback, stall signal). Two final parity gaps remained before Goal Runner could be retired for unattended runs, alongside 5 high-utility workflow improvements:

1. **Gap A (Auto-Resume):** Unfinished `:active` plans survived restarts on disk but had no bounded `resumable-plans` / `record-resume!` / `resume-prompt` contract.
2. **Gap B (Auto-Escalation):** `:escalate-recommended? true` from `plan complete` was only advisory; `core/run-turn!` did not automatically flip `@infered-tier` to `"strong"` (or `:plan/escalation-model`) on the next round.
3. **5 Improvements:**
   - **Step Dependencies (`:depends-on`):** Enforce DAG ordering on `start`/`complete` so dependent steps cannot execute out of order.
   - **Per-Step Duration & Total Elapsed Timing:** Track `:duration-ms` per step and render compact `(1.2s)` timings + `Plan completed and archived in Xs.` on the live Telegram card.
   - **Whole-Plan `verify_all_cmd` Acceptance Gate:** Run a final global predicate before archiving a completed plan (full Goal-Runner world-predicate parity).
   - **Adaptive `skip` & `add_step` Actions:** Allow skipping obsolete steps (`⏭️`) with a reason (non-blocking for Completion Gate/archive) and appending newly discovered steps mid-flight without resetting completed work.
   - **Bounded Plan History Archive & `bb plan` CLI:** Snapshot completed plans to `state/plans/archive/` (pruned to last 50) and expose `bb plan [active|archive|show]`.

---

## 2. Rich Hickey Gap Analysis

| Capability | Axiom Goal Runner (`bb goal`) | Normal Prompt (`v1.125.0`) | Unified Plan Engine v2 (`v1.126.0`) |
| :--- | :--- | :--- | :--- |
| **Post-restart auto-resume** | Watcher restarts `act.sh` | Manual `"continue"` | `plan/resumable-plans` + `record-resume!` (bounded `:max-resumes 3`) + `resume-prompt` |
| **Automatic model escalation** | Escalation rungs (`cheap → smart`) | Advisory `:escalate-recommended?` only | `core/run-turn!` automatically escalates `@infered-tier` to `"strong"` (and `:plan/escalation-model` if configured) on `:escalate-recommended?` |
| **Step dependency DAG** | Single monolithic `act.sh` | Flat list | Optional `:depends-on [1 2]` enforced mechanically on `start`/`complete` |
| **Whole-plan acceptance gate** | `project.edn` predicates | Per-step `verify_cmd` only | Optional `verify_all_cmd` on `plan init` required before `:status :completed` |
| **Mid-flight adaptation** | Manual `project.edn` edit | `init` wipes progress | `skip` (`⏭️`) + `add_step` preserve completed work & timings |
| **Per-step timing + archive** | Raw JSONL iteration logs | No duration, overwritten on next plan | Per-step `:duration-ms`, Telegram card timings, `state/plans/archive/` (last 50) + `bb plan` CLI |

### Complexity vs. Utility

- **Complexity:** Low (~140 LOC inside existing `plan.clj`, +10 LOC in `core.clj`, +5 LOC in `tools.clj` & `bb.edn`; **0 new dependencies**, `plan.clj` stays `< 430 LOC`).
- **Utility:** Achieves **100% functional parity** with Goal Runner while eliminating the `project.edn`/`act.sh`/watcher failure surface.

---

## 3. Architecture & Live Wiring

1. `src/bb_agent/plan.clj` (< 450 LOC, registered in `certification/core-new-modules`):
   - `init-plan!` supports string or `{:title :depends-on}` steps + optional `:verify-all-cmd` & `:max-resumes`.
   - `start-step!` & `complete-step!` enforce `:depends-on` (must be `:done` or `:skipped`).
   - `complete-step!` computes `:duration-ms`, runs `:verify-all-cmd` before final archive, and snapshots archived plans into `state/plans/archive/` (pruned to 50).
   - `skip-step!`, `add-step!`, `resumable-plans`, `record-resume!`, `resume-prompt`, `list-archived-plans`, `-main` (`bb plan`).
2. `src/bb_agent/core.clj`:
   - Auto-escalate `@infered-tier` to `"strong"` (and `:plan/escalation-model` if set) when any tool result carries `:escalate-recommended? true`, setting `:plan/escalated? true` on the turn.
3. `src/bb_agent/tools.clj` & `bb.edn`:
   - Document `skip`, `add_step`, `verify_all_cmd`, `reason` on `plan` tool; add `bb plan` CLI task.
4. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **208 → 210 probes**.
