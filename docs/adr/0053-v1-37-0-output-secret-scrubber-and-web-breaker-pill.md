# ADR 0053 — `v1.37.0`: Post-Tool Output Secret Scrubber Middleware & Web Deck Live Tool-Breaker Pill

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.37.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source coding harnesses & observability layers (`agent-redact`, Grafana `agento11y`, Goose, OpenHands) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Research Findings

Fresh 2026 harness security and observability research surfaced two immediate seams where Theseus's existing defenses were only half-wired:

1. **Outbound Tool *Output* Secret Scrubbing (`agent-redact` / OpenHands):** Theseus's `pre-tool-gate` already scans outgoing tool *arguments* via `policy/scan-secrets`, **but** `post-tool-pipeline` did not scrub tool *outputs* (`:stdout`, `:stderr`, `:output`) before ACI offload (`state/tool-outputs/*.txt`) and LLM prompt ingestion. A single `env`, `curl -v`, or verbose error trace from `shell` could leak `sk-...`, `sk-ant-...`, `AKIA...`, or `ghp_...` straight into offload files, trajectories, episodic memory, and upstream LLM providers.
2. **Web Deck Live Tool-Breaker Observability (`agento11y`):** `v1.36.0` shipped `bb-agent.tool-breaker` and `GET /api/tool-breakers` on the backend, but the Web Deck Agent Canvas (`web/js/agent-canvas.js`) did not yet poll or render live circuit-breaker status alongside the Cost-Guard Pill.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (`agent-redact`, `agento11y`, OpenHands) | Theseus `v1.36.0` | Gap & Impact |
|---|---|---|---|
| Tool output secret scrubbing | Real-time redaction middleware before persistence & LLM context | Scans tool *args* in `pre-tool-gate` only; `shell`/`search` outputs unredacted in `post-tool-pipeline` | Credentials printed to `stdout`/`stderr` leak into offload files & LLM prompts |
| Live circuit-breaker UI visibility | Real-time dashboard badge showing open/probing external tools | Backend `GET /api/tool-breakers` exists; Web Deck does not poll or render it | Operators must curl API manually to see tripped external tools |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Run `policy/scan-secrets` at the top of `post-tool-pipeline` (before ACI offload)** | Reuses existing battle-tested regexes, zero new deps, protects offload files + trajectories + LLM context in one choke point | Slight regex pass on `shell`/`search`/external tool outputs (<1ms) |
| **Pure `formatToolBreakersPill` + `GET /api/tool-breakers` poll in `web/js/agent-canvas.js`** | Zero `innerHTML`, pure DOM, closes full-stack loop on `v1.36.0` breaker telemetry, unit-tested in Node (`shell.test.mjs`) | Adds 1 parallel lightweight local GET to canvas refresh |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| Post-tool output secret scrubbing before ACI offload (`autonomy_wiring.clj`) | 1 | 5 | 5 | **SHIP in `v1.37.0`** |
| Web Deck Live Tool-Breaker Pill (`web/js/agent-canvas.js` + `shell.test.mjs`) | 1 | 4 | 5 | **SHIP in `v1.37.0`** |
| Full OpenTelemetry external collector export | 4 | 3 | 2 | **DEFER** (heavy infra dep; local Web Deck + JSONL receipts suffice) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/autonomy_wiring.clj`:** Add `scrub-output-secrets` helper running `policy/scan-secrets` over `:stdout`, `:stderr`, `:output`, `:text`, `:content` for `shell`, `search`, `web_search`, `browser_read`, `a2a_task` at the **start** of `post-tool-pipeline` (before ACI compression & disk offload), attaching `:security/redacted-secrets` when findings occur.
2. **`web/js/agent-canvas.js` + `test/web/shell.test.mjs`:** Export pure `formatToolBreakersPill(data)`, poll `/api/tool-breakers` in `refresh()`, render pill in `renderContextTab`, and add Node web test `#27`.
3. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj`:** Expand chaos suite from 41 to **43 probes** (`:post-tool-output-secret-scrub`, `:policy-secret-firewall-redacts-multi`).
4. **`test/bb_agent/v137_output_scrub_test.clj` + `bb.edn`:** Red/Green TDD suite registered in `bb.edn`.
