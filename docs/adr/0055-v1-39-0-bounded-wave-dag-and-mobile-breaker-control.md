# ADR 0055 — `v1.39.0`: Bounded-Concurrency Beads DAG Wave Planner & Mobile/Web Circuit-Breaker Control

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.39.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source coding harnesses & Telegram control planes (OpenHands, Mecatl, `claude-code-telegram`, `agents-over-telegram`) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 harness research on **Structured DAG Wave Scheduling** and **Telegram Mobile Control Planes** paired with direct source inspection (`src/bb_agent/beads.clj`, `src/bb_agent/telegram_intake.clj`, `src/bb_agent/web_routes.clj`) surfaced two concrete gaps:

1. **Unbounded & Silently-Unblocked Wave Planning (`beads.clj`):** `beads/plan-waves` had no `:max-parallel` concurrency cap and silently dumped unschedulable beads (missing/unsatisfied dependency IDs) into the final wave as if they were ready to run. Operators also had no `/beads waves` command to preview the parallel wave plan before execution.
2. **Missing Mobile/Web Breaker Reset Control (`tool_breaker.clj`, `telegram_intake.clj`, `web_routes.clj`):** While `v1.36.0`–`v1.37.0` added per-tool circuit breakers and read-only Web Deck telemetry, operators on Telegram had no `/breakers` status or `/breakers reset` command, and Web Deck had no owner-guarded `POST /api/tool-breakers/reset` endpoint to clear a tripped circuit after resolving an upstream outage.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (OpenHands, Mecatl, `claude-code-telegram`) | Theseus `v1.38.0` | Gap & Impact |
|---|---|---|---|
| Bounded DAG wave scheduling | `plan_waves(tasks, max_parallel)` returns `(waves, blocked)` with explicit concurrency cap & blocked set | `beads/plan-waves` unbounded; dumps blocked beads into final wave | Unbounded parallelism and silent execution of unmet-dependency beads |
| Telegram mobile circuit-breaker control | Mobile `/status` + `/breakers` inspect & reset commands | `/cost`, `/heal`, `/outbox` exist; no `/breakers` command | Operator cannot inspect or clear open tool circuits from mobile |
| Web Deck owner breaker reset | Authenticated POST control endpoint for resetting tripped breakers | Read-only `GET /api/tool-breakers` only | Must restart daemon or wait full cooldown even after fixing upstream |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Backward-compatible `beads/plan-waves-report [ws {:keys [max-parallel]}]` + `/beads waves`** | Preserves existing 1-arity `plan-waves` callers while adding bounded concurrency, explicit `:blocked` separation, and human-readable wave previews | Slightly richer return map in `plan-waves-report` vs raw vector in `plan-waves` |
| **`tool-breaker/format-report` + Telegram `/breakers [reset]` + `POST /api/tool-breakers/reset`** | Full mobile + Web Deck operator control, owner-guarded HTTP write route (`http/guarded-owner`), zero new deps | Minimal 25 LOC across 4 existing files |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| `beads/plan-waves-report` (`:max-parallel` + `:blocked`) + `/beads waves` | 1 | 5 | 5 | **SHIP in `v1.39.0`** |
| `tool-breaker/format-report` + `/breakers [reset]` + `POST /api/tool-breakers/reset` | 1 | 5 | 5 | **SHIP in `v1.39.0`** |
| Full ephemeral Postgres schema branching per wave | 5 | 3 | 1 | **DEFER** (heavy infra dep; SQLite/EDN isolation already zero-daemon) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/beads.clj`:** Add `plan-waves-report [ws opts]` supporting optional `:max-parallel` and separating unmet-dependency beads into `:blocked`, plus `waves` subcommand in `handle-command!`.
2. **`src/bb_agent/tool_breaker.clj`:** Add `format-report []` summarizing closed/open/half-open tool circuits.
3. **`src/bb_agent/telegram_intake.clj`:** Add `:breakers` command (`/breakers` and `/breakers reset`).
4. **`src/bb_agent/web_routes.clj` + `src/bb_agent/web.clj`:** Add owner-only `POST /api/tool-breakers/reset` (`routes/handle-tool-breakers-reset`).
5. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v139_waves_breakers_test.clj`:** Expand chaos suite from 45 to **47 probes** (`:beads-wave-planner-bounded-and-blocked`, `:tool-breaker-report-and-operator-reset`).
