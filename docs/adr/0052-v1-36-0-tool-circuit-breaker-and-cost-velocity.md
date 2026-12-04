# ADR 0052 — `v1.36.0`: Per-Tool Runtime Circuit Breaker & Cost-Guard Velocity Enforcement

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.36.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source agent harnesses & runtime governance middleware (Observyze, Waxell, Omnigent, OpenHands, amux) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Research Findings

Fresh 2026 agent harness research highlighted two failure modes in long-running autonomous daemons that single-turn guards do not catch:

1. **Per-Tool Runtime Circuit Breakers (`Closed` → `Open` → `Half-Open`):** Theseus already breaks intra-turn doom loops (`bb-agent.doom-loop`, `v1.32.0`) and LLM provider outages, **but** when an external network/MCP tool (`web_search`, `browser_read`, `a2a_task`, `mcp_*`) is suffering an upstream outage across turns or cron invocations, each new turn still hammers the broken tool, burning latency and tokens. A stateful, cooldown-gated per-tool circuit breaker fails fast after `N` consecutive failures (default `3`), probes cleanly in `:half-open` after cooldown (default `60s`), and resets to `:closed` on the first `:ok` — while deliberately excluding local dev tools (`shell`, `edit_file`, `read_file`) so normal Red/Green TDD failures never false-trip.
2. **Economic Velocity Enforcement (Burn-Rate Spike Gate):** A 24-hour daily cap (`$25/day`) alone cannot stop a runaway unattended loop from burning `$3` in 4 minutes before the daily ceiling is hit. Adding a rolling short-window velocity tracker (default 10 minutes, optional `:cost-guard/velocity-usd`) into `bb-agent.cost-guard` catches sudden spend spikes immediately while preserving TYSA unpriced-token honesty.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (Observyze, Waxell, Omnigent) | Theseus `v1.35.0` | Gap & Impact |
|---|---|---|---|
| Cross-turn per-tool circuit breaker | `Closed` / `Open` / `Half-Open` per-tool state machine with cooldown & live telemetry | Intra-turn `doom-loop` only; no cross-turn external tool circuit breaker | Upstream `web_search` / `browser_read` / `a2a_task` / `mcp_*` outages waste turns & tokens repeatedly |
| Spend velocity / burn-rate guard | Short-window burn-rate ceiling alongside daily/session caps | Rolling 24h daily + per-session caps only (`cost_guard.clj`) | Fast runaway loop can burn dollars in minutes before hitting daily cap |
| Operator visibility | HTTP control-plane endpoint for live breaker states | `/api/cost-guard` exists; no `/api/tool-breakers` endpoint | Operators & Web Deck cannot inspect tripped external tools |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Dedicated `bb-agent.tool-breaker` scoped to external/MCP tools (`web_search`, `browser_read`, `a2a_task`, `mcp_*`)** | Pure state transitions + tiny atom store; zero false trips on local TDD tools; live `GET /api/tool-breakers` telemetry | In-memory per-daemon state (intentional: circuits reset cleanly on daemon restart) |
| **Rolling 10-minute velocity window in `bb-agent.cost-guard`** | Reuses existing `usage.edn` stream, zero new files/deps, opt-in `:cost-guard/velocity-usd` cap | Requires accurate event timestamps (falls back cleanly when timestamps absent) |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| `bb-agent.tool-breaker` + `autonomy_wiring` + `GET /api/tool-breakers` | 2 | 5 | 5 | **SHIP in `v1.36.0`** |
| Cost-Guard 10-minute velocity burn-rate tracking & cap | 1 | 5 | 5 | **SHIP in `v1.36.0`** |
| Containerized Firecracker micro-VM per subagent | 5 | 4 | 1 | **DEFER** (violates zero-new-deps / lightweight macOS Babashka runtime) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/tool_breaker.clj`:** Pure state transitions + atom-backed per-tool circuit breaker (`guarded-tool?`, `allow?`, `record-outcome!`, `snapshot`, `reset!`), supporting `:threshold` (default `3`), `:cooldown-ms` (default `60000`), and `:now-ms` for deterministic testing.
2. **`src/bb_agent/autonomy_wiring.clj`:** Wire `tool-breaker/allow?` into `pre-tool-gate` (fail fast when `:open`) and `tool-breaker/record-outcome!` into `post-tool-pipeline` for guarded tools.
3. **`src/bb_agent/web_routes.clj` + `src/bb_agent/web.clj`:** Expose `GET /api/tool-breakers` returning `{:breakers ...}`.
4. **`src/bb_agent/cost_guard.clj`:** Track rolling 10-minute `:velocity-usd` & `:velocity-turns` in `summarize-spend`; enforce optional `:cost-guard/velocity-usd` in `evaluate` and surface velocity in `format-report`.
5. **`src/bb_agent/certification.clj` + `src/bb_agent/chaos_harness.clj` + `test/bb_agent/v136_breaker_velocity_test.clj`:** Add `"src/bb_agent/tool_breaker.clj"` to `core-new-modules`; expand chaos suite from 39 to **41 probes** (`:tool-breaker-open-cooldown-half-open`, `:cost-guard-velocity-spike-halt`).
