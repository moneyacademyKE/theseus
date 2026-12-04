# ADR 0048 — Zero-Loss Tool Offload, Failure-Signature Doom-Loop Breaker & Live Cost Guard (`v1.32.0`)

- **Status:** Accepted & Implementing (`v1.32.0`, 2026-12-04)
- **Deciders:** Theseus maintainers
- **Follows:** [ADR 0047](0047-v1-31-0-deadcode-prune-and-autonomy-wiring.md)

## Context & 2026 Harness Scouting

A fresh survey of 2026 autonomous coding harnesses and forks — including `frangelbarrera/agentic-harness` (75%/100% Cost Guard middleware), `chenzhiyong1994/dsh-cost-guard` (live token/USD budget telemetry), `BeeuniLab/pheragent` (failure-driven rollback & loop breaking), `Tianshu Harness` (evidence-gated turns), `safety-research/agent-transcript-editor` (externalized artifact/transcript handles), and the OpenCrabs benchmark bar — surfaced three concrete, high-ROI gaps in Theseus `v1.31.0`:

---

## Rich Hickey Gap Analysis

| Capability | OpenCrabs / 2026 Harnesses | Theseus `v1.31.0` | Gap & Impact |
|---|---|---|---|
| **Verbose Tool Output Spillover** | Offload giant stdout/logs to durable file handles so the model gets a compact head/tail summary *and* can `read_file` any omitted slice on demand | `aci/compress-tool-output` truncates via `head-tail-window` and discards the middle forever | Forces redundant re-execution of slow test suites whenever an error line falls in the middle |
| **Exit-Code Tool Repair** | Intercepts non-zero shell exit codes and injects immediate actionable recovery hints into tool feedback | `aci/diagnose-exit` exists (`aci.clj:188`) but is only called in unit tests — never wired into `post-tool-pipeline` | Raw exit 126/127/137/EADDRINUSE errors invite blind retries instead of targeted fixes |
| **Failure-Signature Doom-Loop Breaker** | Detects repeated *identical errors* across varying commands and breaks the loop (strategy-shift nudge -> circuit breaker halt) | `core.clj` + `tool_repeat.clj` only catch identical `(tool, canonical-args)` calls; 3 different commands failing with the same stack trace burn rounds freely | Unattended hourly/daemon runs can waste 10–15 rounds retrying variations of the same broken command |
| **Real-Time Cost Guard & Budget Gate** | Pre-turn/session/daily USD budget enforcement (`warn` at 75%, `halt` at 100%) + live API/HUD readout | `usage.clj` logs priced spend *after* turns finish; zero pre-turn budget gate, zero `/api/cost-guard` endpoint, zero `/cost` command | Unattended cron/orchestrator runs have no hard spend ceiling |

---

## Benefits & Tradeoffs

1. **Zero-Loss Tool Output Offload (`aci/offload-output!` + `autonomy_wiring/post-tool-pipeline`):**
   - *Benefits:* Zero lost diagnostics; `0600` private files under `state/tool-outputs/` allowlisted in `state_hygiene.clj`; agent can slice exact line ranges via `read_file`.
   - *Tradeoffs:* Writes small `.txt` files on disk for outputs >4KB (mitigated by gating on `live-provider?` or `:autonomy/record-in-tests?` and keeping files private).
2. **Failure-Signature Doom-Loop Breaker (`bb-agent.doom-loop` + `core.clj`):**
   - *Benefits:* Pure functional state machine reusing `action-receipts/failure-key` (PII-free SHA-256 normalized error hash) — nudges at 2 consecutive identical failure keys, trips cleanly at 3 with structured `:turn/doom-loop? true`. Also promotes `action-receipts/failure-key` from test-only to live prod.
   - *Tradeoffs:* Only counts *failing* tool results (`:status :error` or non-zero `:exit/code`); any clean `:ok` tool call resets the streak immediately so legitimate multi-step debugging is never interrupted.
3. **Real-Time Cost Guard (`bb-agent.cost-guard` + `autonomy_wiring.clj` + `core.clj` + `web_routes.clj` + `telegram_intake.clj`):**
   - *Benefits:* Honors `usage.clj`'s TYSA honesty rule (separates priced USD from unpriced token totals — never invents fake `$0.00` denominators); default unlimited (`nil` cap) for interactive users so nothing breaks unless budgets (`:cost-guard/daily-usd` or `:cost-guard/session-usd`) are configured; exposes `bb cost-guard`, `/cost`, and `GET /api/cost-guard`.
   - *Tradeoffs:* Reads `state/usage.edn` once per turn start (fast local EDN read, fail-open on corrupt file).

---

## Complexity vs. Utility Matrix

| Pillar | New Code | Complexity | Operational Utility | Recommendation |
|---|---|---|---|---|
| Zero-Loss Tool Offload + `aci/diagnose-exit` wiring | ~40 LOC in `aci.clj` + `autonomy_wiring.clj` | Very Low | High (eliminates blind re-runs & exit-code loops) | **Ship now** |
| Failure-Signature Doom-Loop Breaker (`bb-agent.doom-loop`) | ~95 LOC + 15 LOC in `core.clj` | Low (pure state machine) | Very High (stops unattended failure spirals) | **Ship now** |
| Real-Time Cost Guard (`bb-agent.cost-guard`) | ~125 LOC + CLI/route/intake hooks | Low | High (hard spend guardrails for hourly crons) | **Ship now** |

## Actionable Decision

Ship all three pillars together as **`v1.32.0`** with Red/Green TDD, expand `bb chaos` from 30 to **33 deterministic probes**, register both new modules in `certification/core-new-modules`, and verify `100/100 (Grade A+)` with `0` dead vars before cutting the release.
