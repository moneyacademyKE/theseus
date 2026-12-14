# Rich Hickey Gap Analysis: Code Mode Toolcalls for Theseus (`2026-12-14`)

- **Empirical Baseline (`v1.130.0`, measured live):**
  - `tools/definitions`: **32 tools**, **27,527 chars (~6,881 input tokens)** re-sent on **every single LLM round**.
  - Existing Code Mode foundation: `src/bb_agent/workflow.clj` (`316 LOC`) already runs an isolated zero-interop Babashka SCI sandbox (`:classes {:allow []}`, denies `slurp`/`spit`/`load-file`/`eval`) with `call-tool`, `agent`, `make-agent`, `parallel`, `pipeline`, `trajectory`, `phase`, `log`.
- **External Benchmarks Verified (2025–2026):**
  - **Cloudflare Code Mode (MCP):** Compresses entire APIs down to 2 tools (`search` + `execute`), cutting schema tokens by **99.9%** (1.17M → ~1k tokens).
  - **Anthropic Programmatic Tool Calling (PTC):** Runs loops, filters, and fan-outs inside a sandbox so intermediate payloads never enter the LLM context window (**90%–98.7%** token reduction on multi-step fan-outs; 150k → ~2k tokens).

---

## 1. Feature-Set Comparison Matrix

| Capability | Classic JSON Toolcalls (Theseus Default) | Current `run_workflow` (`workflow.clj`) | Cloudflare / Anthropic Code Mode | **Proposed Theseus Code Mode v2** |
|---|---|---|---|---|
| **Tool schemas sent per turn** | 32 tools (~6,881 tok/turn) | Still 32 tools (~6,881 tok/turn) | 2 tools (`search` + `execute`, ~450–1,000 tok) | **2–3 tools** (`discover_tools` + `run_workflow` [+ `plan`], **~450 tok — 93.5% cut**) |
| **Multi-step batching in 1 LLM round** | No (N rounds, N×6,881 tok) | Yes (`call-tool` in SCI) | Yes (TS/Python script in sandbox) | Yes (Clojure/Babashka script in zero-interop SCI) |
| **Intermediate payload filtering** | No (raw outputs bloat context) | Yes (only final return value leaves SCI) | Yes | Yes + `aci/bounded-with-offload!` |
| **Ergonomic typed tool SDK in sandbox** | N/A | No — stringly-typed `(call-tool "read_file" {:path ...})` | Auto-generated typed SDK (`mcp.foo.bar(...)`) | **Auto-generated `t/*` SCI namespace** from `tools/definitions` (`(t/read-file {:path ...})`, `(t/search ...)`, `(t/help "clj_edit")`, `(t/list)`) |
| **Ergonomic unwrap / fail-fast** | N/A | Manual `:status` map checks | Exceptions on tool error | **`t/ok!` / `call-tool!`** unwraps `:output`/`:data` or throws structured `ex-info` |
| **Security & approval enforcement** | `tool/handle-tool-request` | Enforced on every `call-tool` + taint tracking | Isolate boundary | Identical `handle-tool-request` + taint + non-blocking approval + `max-tool-calls` cap |
| **Parallel fan-out** | Model emits N parallel calls (all outputs enter context) | `(parallel items f {:max-concurrency 4})` | `Promise.all(...)` | `(parallel items (fn [x] (t/read-file {:path x})))` — only distilled summary enters context |
| **Toggleable mode per session/config** | Always 32 tools | Always advertised alongside 31 others | Server-level | **`/codemode [on\|off\|hybrid]`** + `:tools/mode :codemode` in `config.edn` |
| **New dependencies** | 0 | 0 (`sci.core` built into `bb`) | V8 isolate / container | **0** (`sci.core` already built into Babashka) |

### Feature-Difference Explanations
- **Why current `run_workflow` alone isn't capturing the 93% token win:** Because `core/run-turn!` still sends all 32 JSON tool schemas (~6,881 tokens) on every round. Models also default to familiar individual JSON tools when all 32 are sitting in the tool array, instead of batching inside `run_workflow`.
- **Why an auto-generated `t/*` namespace beats hand-written wrappers:** `tools/definitions` is already pure Clojure data. Generating the `t` namespace dynamically from `tools/definitions` at `sci/init` time (converting `snake_case` → `kebab-case`, e.g., `read_file` → `t/read-file`, `tg_userbot` → `t/tg-userbot`) guarantees **zero drift** whenever a tool is added or retired (like `launch_goal` in `v1.127.0` or `tg_userbot` in `v1.128.0`) — classic Rich Hickey data-driven design.
- **Why Babashka SCI is strictly better than V8/Docker isolates for Theseus:** Zero startup latency (~1 ms vs 50–300 ms), zero external daemon/container, zero new dependencies, and native EDN/map manipulation (`filter`, `group-by`, `keep`, `reduce`, `->`) where LLMs excel.

---

## 2. Solution Options: Benefits & Trade-offs

| Option | Design | Benefits | Trade-offs |
|---|---|---|---|
| **A. Status Quo (32 JSON tools + `run_workflow`)** | Leave all 32 schemas in every turn | Zero work; familiar for weak models | Wastes ~6,881 tok/turn (137k+ tok over 20 rounds); ping-pong tool-call burn |
| **B. Hard Code-Mode-Only (delete direct JSON tools)** | Force every turn through `run_workflow` only | Maximum schema savings (~93.5%) | Hurts trivial 1-call turns (`read_file` of 1 file takes a script wrapper) and weaker models that occasionally mistype Clojure parens |
| **C. Hybrid + Toggleable Pure Code Mode (`bb-agent.codemode` + `workflow.clj` v2) (Recommended)** | 1) Auto-generate `t/*` + `t/help` + `t/list` + `t/ok!` inside `workflow.clj` SCI sandbox.<br>2) Add `:tools/mode` (`:classic` 32 tools · `:hybrid` core 6 tools + `run_workflow` + `discover_tools` · `:codemode` 2 tools: `discover_tools` + `run_workflow`) toggleable via `/codemode` or `config.edn`.<br>3) Add `tool_efficiency` nudge when a turn burns 4+ sequential read/search calls that belong in 1 Code Mode script. | **75%–93.5% schema token cut**, zero new deps, zero drift (generated from `tools/definitions`), keeps 1-call trivial tasks instant in `:hybrid`, unlocks full 2-tool Cloudflare/Anthropic Code Mode in `:codemode` | Small (~150 LOC) addition across `workflow.clj`, `tools.clj`, `core.clj`, `telegram_intake.clj` |

---

## 3. Complexity vs. Utility Matrix

| Option | Complexity Added | Token Savings (Schema + Fan-out) | Model Ergonomics | Verdict |
|---|---|---|---|---|
| **A. Status Quo** | None | 0% | Good for 1-offs, poor for fan-outs | Reject |
| **B. Hard Code-Mode-Only** | Low | 93.5% schema / 95%+ fan-out | Friction on 1-call trivial edits | Reject (too rigid) |
| **C. Hybrid + Toggleable Code Mode v2** | **Low (~150 LOC, 0 deps)** | **75% (`:hybrid`) to 93.5% (`:codemode`) schema + 95%+ fan-out** | **Best of both worlds** | **Adopt** |

---

## 4. Weighted Recommendation

**Weights:** Token & Latency Savings (**40%**) · Simplicity & Data-Driven Design (**30%**) · Model Reliability (**20%**) · Speed to Ship (**10%**).

| Option | Savings (40%) | Simplicity (30%) | Reliability (20%) | Speed (10%) | Weighted Score |
|---|---|---|---|---|---|
| A. Status Quo | 2 | 10 | 8 | 10 | **6.4** |
| B. Hard Code-Mode-Only | 10 | 8 | 6 | 9 | **8.5** |
| **C. Hybrid + Toggleable Code Mode v2** | **9.5** | **9.5** | **9.0** | **9.0** | **9.35 (Winner)** |

### Actionable Implementation Plan (1 Clean Release: `v1.131.0`)
1. **Auto-generated `t/*` SCI Tool SDK in `src/bb_agent/workflow.clj`:**
   - Dynamically generate `t/<kebab-name>` functions from `tools/definitions` at `sci/init` time (e.g., `(t/read-file {:path "..."})`, `(t/search {:pattern "..."})`, `(t/tg-userbot {:action "topics" :chat "..."})`), all routing through `call-tool-fn` (so taint, secret firewall, approval, and `max-tool-calls` are 100% preserved!).
   - Expose `(t/list)`, `(t/search "query")`, `(t/help "tool_name")`, and `(t/ok! res)` / `(call-tool! name args)` inside the SCI sandbox.
2. **Code Mode Tool-Schema Projection (`src/bb_agent/tools.clj` + `src/bb_agent/core.clj`):**
   - Support `:tools/mode`:
     - `:classic` (default until opted in): all 32 tools (~6,881 tok)
     - `:hybrid`: 7 core tools (`read_file`, `edit_file`, `write_file`, `shell`, `plan`, `discover_tools`, `run_workflow`) (~1,500 tok, **~78% schema savings**)
     - `:codemode`: 2 tools (`discover_tools`, `run_workflow`) + `plan` (~600 tok, **~91% schema savings**)
   - Inject a compact 6-line Code Mode cheat-sheet into the system prompt when `:codemode` or `:hybrid` is active so the model immediately knows `(t/list)`, `(t/help ...)`, `(t/read-file ...)`, `(parallel ...)`, and `(t/ok! ...)`.
3. **Interactive `/codemode [on|off|hybrid|status]` Slash Command (`telegram_intake.clj`):**
   - Switch modes live per-session (or persist in `config.edn`) without restarting.
4. **Red/Green TDD + 2 Chaos Probes (`214 → 216/216`):**
   - Pin `t/*` auto-generation, `t/ok!` fail-fast + taint propagation, schema token reduction (`>75%` hybrid / `>90%` codemode), and `/codemode` switching.
