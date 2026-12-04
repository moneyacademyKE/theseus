# ADR 0056 — `v1.40.0`: Golden-Preserving Trajectory TTL GC & Web Deck Interactive Breaker Reset (`aria-live`)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.40.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source agent evaluation & control-plane harnesses (`AgentLens`, `Harness²`, OpenHands, Goose) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 harness research on **Golden Trajectory Retention** and **Accessible Web Control Planes** paired with source inspection (`src/bb_agent/eval_harness.clj`, `src/bb_agent/self_heal.clj`, `web/js/agent-canvas.js`) revealed two concrete gaps:

1. **Unbounded `.traj.edn` Growth (`eval_harness.clj` + `self_heal.clj`):** Every live turn saves a `.traj.edn` file under `<home>/state/evals/trajectories/`, yet no TTL garbage collector existed — unlike `state/tool-outputs/` (`v1.33.0`) and `state/outbox/dead/` (`v1.34.0`). A naive TTL delete would risk wiping golden regression replay trajectories, so pruning must preserve any trajectory marked golden (by filename `"golden"` or `:metadata {:golden? true}`).
2. **Read-Only Web Deck Breaker Pill (`web/js/agent-canvas.js`):** `v1.39.0` shipped owner-guarded `POST /api/tool-breakers/reset`, but the Web Deck Agent Canvas still rendered the Tool-Breakers pill as read-only text without an interactive `Reset Breakers` control or WCAG `role="status"` / `aria-live="polite"` live-region attributes.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (`AgentLens`, `Harness²`, OpenHands) | Theseus `v1.39.0` | Gap & Impact |
|---|---|---|---|
| Golden-preserving trajectory retention | Automatic TTL pruning of routine traces while pinning golden replays | `state/evals/trajectories/` grows without bound | Disk accumulation over months of daemon uptime |
| Web UI interactive breaker reset + A11y | One-click reset button + `aria-live="polite"` status pills | Read-only pill; no reset button or `aria-live` | Operator must switch to Telegram or curl to reset a tripped breaker |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **`eval-harness/prune-trajectories!` (30d TTL, golden-safe, dry-run default) wired into `self_heal`** | Bounds disk footprint automatically on boot & `bb heal --apply`, never deletes golden fixtures, zero new deps | Reads expired `.traj.edn` metadata once to check `:golden?` before deleting |
| **Interactive `Reset Breakers` button + `role="status"` / `aria-live="polite"` in `agent-canvas.js`** | Pure zero-`innerHTML` DOM, WCAG 2.2 AA live-region semantics, closes full-stack loop on `POST /api/tool-breakers/reset` | Shown only when a breaker is open/probing to keep nominal UI uncluttered |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| Golden-preserving trajectory TTL GC (`eval_harness.clj` + `self_heal.clj`) | 1 | 5 | 5 | **SHIP in `v1.40.0`** |
| Web Deck `Reset Breakers` button + `aria-live="polite"` (`agent-canvas.js`) | 1 | 4 | 5 | **SHIP in `v1.40.0`** |
| Secondary LLM-as-a-Judge trajectory scoring | 4 | 3 | 2 | **DEFER** (adds live LLM cost & nondeterminism to offline CI gates) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/eval_harness.clj`:** Add `default-trajectory-ttl-ms` (30d) and `prune-trajectories! [opts]` (`:apply? false` default; preserves golden trajectories by filename `"golden"` or `get-in [:metadata :golden?]`).
2. **`src/bb_agent/self_heal.clj`:** Wire `:stale-trajectories` into `diagnose` and `:pruned-trajectories` into `heal! {:apply? true}`.
3. **`web/js/agent-canvas.js` + `test/web/shell.test.mjs`:** Add `role="status"` + `aria-live="polite"` to telemetry pills and wire interactive `Reset Breakers` button calling `POST /api/tool-breakers/reset` when `bPill.tone !== 'ok'`, pinned by Node test `#28`.
4. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v140_traj_gc_test.clj`:** Expand chaos suite from 47 to **49 probes** (`:eval-trajectory-ttl-gc-preserves-golden`, `:eval-trajectory-scrubs-secrets-on-record`).
