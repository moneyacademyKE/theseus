# ADR 0061 — Infered Router Protocol Optimization & Long-Horizon Execution (`v1.45.0`)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Release:** `v1.45.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`), grounded in direct inspection of `/Users/moe/Projects/infered-local/src/worker.js` and live dogfooding of `bb-agent.core/run-turn!` against `:infered-local` (`http://127.0.0.1:8790/v1`) and `:infered-router` (`https://infered-virtual-router.moneyacad.workers.dev/v1`).

---

## 1. Context & Empirical Baseline Dogfood Findings

Live dogfooding of `core/run-turn!` on a multi-step workspace coding task against `:infered-local` (`infered/auto`) surfaced **five concrete bottlenecks** hurting long-horizon reliability, latency, and observability:

1. **Missing `X-Session-ID` Affinity Header:**
   - `infered-local/src/worker.js:308-312` uses `X-Session-ID` for KV prefix-cache session pinning (`getSessionPin` / `recordSessionPin`). Without it, Infered falls back to a conversation-head fingerprint, which breaks every time Theseus updates `plan-ctx`, injects episodic recall, or compacts history — causing model flapping (`mm/MiniMax-M2.7` ↔ `cb/deepseek-v4.1-flash`) and prefix-cache misses on long-horizon tasks.
2. **Unused `X-Infered-Tier: strong` Escalation Header:**
   - `infered-local/src/worker.js:306` natively supports `X-Infered-Tier: strong` to start routing at the strong link of a chain. When Theseus hits a `doom-loop` nudge, `tool-repeat` period-2 ping-pong cycle, or `loop-break` fallback, it kept retrying on the default budget tier instead of signaling Infered to escalate.
3. **Discarded Infered Routing Telemetry Headers:**
   - Infered returns `x-infered-selected-model`, `x-infered-provider`, `x-infered-savings-pct`, `x-infered-latency-ms`, `x-infered-ttft-ms`, `x-infered-cache`, `x-infered-budget-tier`, `x-infered-escalation-level`, and `x-infered-attempts` on every response. Theseus discarded all of them, leaving operators blind to which upstream model served each round and whether session pinning held.
4. **Relative File Paths Ignored `:cwd`:**
   - During our live baseline dogfood, `read_file {:path "math.clj"}` failed with `{:ok? false}` while `shell` ran inside `:cwd`, forcing the agent to waste 3 full LLM rounds running `ls -la && pwd` and retrying with absolute paths.
5. **Timeout & Local-Model Misclassification:**
   - `infered-local` has a 30s internal pre-commit cascade (returning `504` at ~30.04s); a 30s client timeout races Infered's own 30s budget, whereas `45000ms` lets Infered's cascade settle cleanly while still failing over in 45s (not 120s) if local Wrangler wedges.
   - `core.clj:1006` passed `:local-model? (= :infered-local active-provider)`, misclassifying a cloud frontier router as a weak local model.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | 2026 Router-Aware Harnesses (vLLM/llm-d/Agent-as-Router) | Theseus `v1.44.1` | Theseus `v1.45.0` |
|---|---|---|---|---|
| Explicit Session Affinity (`X-Session-ID`) | Session-scoped requests | Session-centric KV prefix-cache routing | **Missing** (falls back to fragile head hash) | **Sent on every `:infered-local` / `:infered-router` call** (stream & non-stream) |
| Dynamic Tier Escalation (`X-Infered-Tier: strong`) | Manual model switch | Execution-grounded tier escalation on stall/failure | **Missing** | **Auto-escalates to `"strong"` on doom-loop nudge, cycle-2 nudge, or loop-break** |
| Router Response Telemetry (`x-infered-*`) | Provider metadata logging | Latency/TTFT/model/savings observability | **Discarded** | **Parsed into `:infered/meta`** on response & propagated to turn + status events |
| Workspace-Relative File Tool Paths | Unified workspace CWD | Unified tool CWD | **`shell` uses `:cwd`; file tools ignore `:cwd`** | **All file tools resolve relative `:path` against `:cwd`** |
| `:infered-local` Timeout Calibration | Tuned failover budget | Pre-commit budget + margin | 30s (races 30s Wrangler budget) | **45s (`45000ms`)** — clears 30s Wrangler cascade, fails over fast on wedge |

### 2.2 Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Mitigations |
|---|---|---|
| **`X-Session-ID` header on Infered requests** | Keeps KV prefix cache warm across 10–30+ round trajectories, compaction, and plan updates; stops mid-task model flapping. | Zero downside; header is only attached for `:infered-local` and `:infered-router`. |
| **Auto `X-Infered-Tier: strong` escalation** | Rescues stuck long-horizon tasks automatically by moving from budget tier to strong link when doom-loop/cycle-2/loop-break triggers, without burning strong-tier tokens on easy steps. | Slightly higher token cost on escalated rounds — mitigated by escalating ONLY after an explicit struggle signal or explicit `:infered/tier "strong"` config. |
| **Infered response telemetry (`:infered/meta`)** | Full visibility into actual serving model, upstream provider, savings %, TTFT, and escalation level per round and on the completed turn. | Tiny map on response/turn; pure header extraction, 0ms overhead. |
| **Relative `:path` resolution against `:cwd`** | Eliminates 2–3 wasted LLM rounds per workspace task; makes `read_file`/`write_file`/`edit_file`/`list_files`/`search`/`hashline_edit` consistent with `shell`. | Preserves absolute paths (`/foo`), `~` paths, and `checked-read-path`/`checked-write-path` jail checks unchanged. |

### 2.3 Complexity vs. Utility Matrix

| Candidate | Implementation Complexity | Runtime Overhead | Long-Horizon Utility | Verdict |
|---|---|---|---|---|
| `infered-request-headers` (`X-Session-ID`, `X-Infered-Tier`, `X-Infered-Weights`, `X-Infered-Max-Price`) | Low (~25 LOC) | 0ms | **Very High** (KV cache + affinity + escalation) | **Ship now** |
| `extract-infered-meta` from HTTP headers (stream + JSON) | Low (~20 LOC) | 0ms | **High** (observability + dogfood receipts) | **Ship now** |
| Auto-escalate `:infered/tier "strong"` in `core/run-turn!` on struggle | Low (~20 LOC) | 0ms | **Very High** (autonomous recovery on hard steps) | **Ship now** |
| Resolve relative `:path` against `:cwd` in `tool.clj` | Very Low (~12 LOC) | 0ms | **Very High** (saves 2–3 rounds every task) | **Ship now** |
| Calibrate `:infered-local` `:timeout-ms` to `45000` | Trivial | 0ms | **High** (avoids racing 30s pre-commit budget) | **Ship now** |

---

## 3. Decision & Implementation Plan

1. **`src/bb_agent/provider.clj`:**
   - Add pure `infered-provider?`, `infered-request-headers` (emitting `x-session-id`, `x-infered-tier`, `x-infered-weights`, `x-infered-max-price` when present for `:infered-local` / `:infered-router`), and `extract-infered-meta` (reading `x-infered-*` response headers).
   - Wire both into streaming and non-streaming branches of `complete-openai-compatible`.
2. **`src/bb_agent/core.clj`:**
   - Pass `:session/id` and `:infered/tier` in the provider `request` map.
   - Track `infered-tier` across `run-turn!` rounds (auto-escalating to `"strong"` on doom-loop `:nudge`, `tool-repeat` `:cycle-2` nudge, or `loop-break` fallback, emitting `:infered/escalate`).
   - Record `:infered/meta` from each round's response onto `turn*` (`:infered/selected-model`, `:infered/provider`, `:infered/savings-pct`, `:infered/escalation-level`, `:infered/models-seen`).
   - Fix `:local-model? false` for `:infered-local` (line 1006).
3. **`src/bb_agent/tool.clj`:**
   - Resolve relative `:path` against existing `(:cwd cfg)` for `#{"read_file" "write_file" "edit_file" "list_files" "search" "hashline_edit"}` before `pre-tool-gate` and execution.
4. **Live Dogfood & Verification:**
   - Red/Green TDD in `test/bb_agent/v145_infered_router_test.clj` + 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (**59 probes** total).
   - Run a real multi-file long-horizon coding dogfood task end-to-end against live `:infered-local` and verify session affinity, relative file paths, routing telemetry, and clean completion!
