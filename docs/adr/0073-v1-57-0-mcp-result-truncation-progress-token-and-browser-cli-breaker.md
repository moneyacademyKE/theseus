# ADR 0073 — MCP Result Truncation Transparency, `_meta.progressToken` & `browser_cli` Circuit-Breaker Parity (`v1.57.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.57.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code MCP client, Codex CLI, OpenCode)

## 1. Context & Problem Statement

Auditing `bb-agent.mcp-client` and `bb-agent.tool-breaker` against 2026 production MCP client hardening standards exposed two concrete reliability gaps:

1. **Unbounded MCP Tool Result Payloads & Missing `_meta.progressToken` (`mcp_client.clj:173–178`):**
   `mcp-client` bounded raw HTTP bodies at `2,000,000` chars (2 MB), but `call-tool` returned `:result :content` text blocks verbatim with no `maxResultSizeChars` ceiling or truncation notice. A single verbose MCP server response (e.g., 500 KB of scraped DOM or DB rows) could blow up downstream context windows. Additionally, `call-tool` had no way to attach `_meta.progressToken` for long-running MCP tool heartbeats.
2. **Missing `browser_cli` in External Tool Circuit Breaker (`tool_breaker.clj:14–15`):**
   `guarded-external-tools` listed `#{"web_search" "browser_read" "a2a_task"}` (plus `mcp_*`), omitting `"browser_cli"` even though `autonomy_wiring/pre-tool-gate` already treats `browser_cli` as an external network tool (SSRF guard, `v1.42.0`). When a headless browser or upstream target degraded, `browser_cli` was never circuit-broken.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / 2026 MCP Clients | Theseus `v1.56.0` | Theseus `v1.57.0` (Target) |
|---|---|---|---|---|
| **Bounded MCP `call-tool` text payloads with explicit truncation notice** | Bounded tool output | `maxResultSizeChars` + explicit truncation footer | **No — raw up to 2 MB returned verbatim** | **Yes — `default-max-result-chars` (`50000`, configurable via `:max-result-chars`), appends `[MCP result truncated: N -> M chars]` + `:truncated? true`** |
| **MCP `_meta.progressToken` support on `call-tool`** | Protocol-compliant | Attaches `_meta.progressToken` | **No** | **Yes — 4-arity `(call-tool client tool args {:progress-token tok})`** |
| **Circuit breaker on `browser_cli`** | External tool breaker | Protocol-layer breaker | **Missing from `guarded-external-tools`** | **Yes — added `"browser_cli"` to `guarded-external-tools` (wired live in `pre-tool-gate`)** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **MCP Result Truncation Transparency & Progress Token (`mcp_client.clj`):**
   - *How it works:* Add `default-max-result-chars` (`50000`) and preserve `:max-result-chars` on `connect` client maps. In `call-tool`, post-process `:ok? true` responses through `bound-tool-result`, clipping any `:type "text"` block in `[:result :content]` whose length exceeds the cap and appending `"\n[MCP result truncated: N -> M chars]"`, setting `:truncated? true` on the response map. Add 4-arity `call-tool` accepting `{:keys [progress-token]}` and attaching `:_meta {:progressToken (str progress-token)}` onto `:params` when present (preserving 3-arity wire shape identically).
   - *Benefits:* Eliminates silent context-window floods from noisy MCP servers while giving models transparent truncation provenance and opt-in progress tokens for long-running MCP tools.
   - *Trade-offs:* Zero overhead on normal MCP tool outputs (`<= 50000` chars).
2. **`browser_cli` Circuit-Breaker Parity (`tool_breaker.clj`):**
   - *How it works:* Add `"browser_cli"` to `guarded-external-tools` (`#{"web_search" "browser_read" "browser_cli" "a2a_task"}`). Because `autonomy_wiring/pre-tool-gate` and `post-tool-pipeline` already query `tool-breaker/guarded-tool?`, `browser_cli` immediately gains automatic 3-failure trip + 60s cooldown + half-open recovery + Web Deck/Telegram `/breakers` visibility.
   - *Benefits:* Stops wasted turns hammering a broken browser backend.
   - *Trade-offs:* Zero.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **MCP `call-tool` result cap + truncation notice + `_meta.progressToken`** | **9/10** (caps 2 MB MCP blasts + 2026 MCP spec progress token) | **10/10** (~28 LOC in `mcp_client.clj`) | **1/10** (pure post-transform) | Zero on outputs `<= 50000` chars | **SHIP NOW** |
| **`browser_cli` circuit-breaker parity** | **8/10** (immediate live wiring into `pre-tool-gate` & `/breakers`) | **10/10** (1 set entry in `tool_breaker.clj`) | **0/10** | Zero | **SHIP NOW** |
| **Full async MCP SSE progress notification background reader** | 6/10 | 3/10 (new background thread per call) | 8/10 | High — thread lifecycle & cancellation complexity | **DEFER** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v157_mcp_truncation_and_browser_cli_breaker_test.clj` (registered in `bb.edn`) verifying:
   - `mcp/call-tool` truncates oversized `:result :content` text blocks cleanly to `:max-result-chars`, appends the `[MCP result truncated: ...]` notice, sets `:truncated? true`, and leaves small results untouched (`:truncated?` nil).
   - 4-arity `mcp/call-tool` sends `:_meta {:progressToken "tok-1"}` on the JSON-RPC params wire while 3-arity omits `:_meta`.
   - `tool-breaker/guarded-tool?` returns `true` for `"browser_cli"`, and 3 consecutive failures trip `autonomy_wiring/pre-tool-gate` (`:source :tool-breaker`) cleanly (resetting breaker in `finally`).
2. **Implementation:** Update `src/bb_agent/mcp_client.clj` and `src/bb_agent/tool_breaker.clj`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (80 → **82 probes**):
   - `:mcp-call-tool-bounds-oversized-result-and-carries-progress-token`
   - `:tool-breaker-guards-browser-cli-in-pre-tool-gate`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
