# ADR 0049 — Active Unicode Smuggling Sanitizer, Offload GC & Web Deck Cost Pill (`v1.33.0`)

- **Status:** Accepted & Implementing (`v1.33.0`, 2026-12-04)
- **Deciders:** Theseus maintainers
- **Follows:** [ADR 0048](0048-v1-32-0-cost-guard-doom-loop-and-tool-offload.md)

## Context & 2026 Harness Scouting

A fresh research pass on 2026 coding-agent security and Web UI governance — including GitHub Copilot's hidden-Unicode/comment stripping & data-taint framing, OpenGuardrails tool-boundary sanitization, and consumption-era Web UI **"Cost Pill"** patterns — identified three high-leverage gaps that directly harden and polish existing Theseus subsystems without adding new modules or dependencies:

---

## Rich Hickey Gap Analysis

| Capability | OpenCrabs / 2026 Harnesses | Theseus `v1.32.0` | Gap & Impact |
|---|---|---|---|
| **Indirect Prompt Injection & Invisible Unicode Smuggling** | Strips zero-width characters, Bidi isolates (`U+2066–U+2069`), and Unicode Tag smuggling (`U+E0000–U+E007F`), and wraps untrusted external outputs in explicit data-taint envelopes | `security/scan-injection` only detects a subset of zero-width chars and appends an advisory note; never strips invisible smuggled characters or frames external tool payloads | Hidden Unicode tag payloads from `web_search`/`browser_read`/`a2a_task` pass verbatim into the LLM prompt |
| **Tool-Output Offload Garbage Collection** | Externalized tool outputs expire via bounded TTL GC so long-running daemons never exhaust disk | `v1.32.0` writes `0600` `.txt` files to `state/tool-outputs/` with no TTL pruning in `self_heal.clj` | Unattended hourly/daemon runs would accumulate unbounded spillover files |
| **Live Web Deck Cost-Guard Pill** | Green/amber/red visual "Cost Pill" surfaces 24h/session spend, unpriced tokens, and budget status directly in the cockpit | `GET /api/cost-guard` shipped in `v1.32.0`, but the Web Deck never fetches or displays Cost Guard status | Operators had to drop to CLI (`bb cost-guard`) or Telegram (`/cost`) to see budget utilization |

---

## Benefits & Tradeoffs

1. **Active Unicode Sanitizer & Data-Taint Envelopes (`bb-agent.security` + `bb-agent.autonomy-wiring`):**
   - *Benefits:* Zero new namespaces (extends existing `security.clj`); strips invisible zero-width, Bidi-override/isolate, and Unicode Tag smuggling bytes before they reach the model; frames `web_search`/`browser_read`/`a2a_task` outputs in `<untrusted_tool_output tool="...">...</untrusted_tool_output>`.
   - *Tradeoffs:* Only mutates external-source tool text (`web_search`, `browser_read`, `a2a_task`), never touching local `read_file` source bytes so legitimate code edits remain byte-exact.
2. **Self-Healing Offload GC (`bb-agent.self-heal`):**
   - *Benefits:* Dry-run-by-default `:stale-tool-outputs` diagnosis + automatic 7-day TTL deletion when `heal! {:apply? true}` runs on boot/daemon ticks.
   - *Tradeoffs:* Defaults to 7 days (`tool-output-ttl-ms`), long enough for post-mortem inspection while bounding disk use.
3. **Web Deck Cost-Guard Pill (`web/js/agent-canvas.js` + `test/web/`):**
   - *Benefits:* Pure DOM (`zero innerHTML`), reuses `GET /api/cost-guard`, renders color-coded status (`ok` / `warn` / `halt`), 24h USD spend, unpriced token count, and cap utilization in the Agent Canvas Context & Budget tab.
   - *Tradeoffs:* One lightweight local JSON fetch when the Agent Canvas Context tab refreshes.

---

## Complexity vs. Utility Matrix

| Pillar | Footprint | Complexity | Operational Utility | Choice |
|---|---|---|---|---|
| Active Unicode Sanitizer + Data-Taint Envelopes | ~35 LOC in `security.clj` + 15 LOC in `autonomy_wiring.clj` | Very Low | Very High (neutralizes invisible prompt-injection smuggling) | **Ship now** |
| Self-Healing `tool-outputs/` TTL GC | ~25 LOC in `self_heal.clj` | Very Low | High (closes disk-growth loop from `v1.32.0`) | **Ship now** |
| Web Deck Live Cost-Guard Pill | ~30 LOC in `agent-canvas.js` + Node test | Very Low | High (completes Web Deck visibility for `v1.32.0` Cost Guard) | **Ship now** |

## Actionable Decision

Ship all three upgrades as **`v1.33.0`** with Red/Green TDD (Clojure + Node Web tests), expand `bb chaos` from `33` to **`35`** deterministic probes (Unicode smuggling neutralization + tool-output TTL GC), verify `0` dead vars via `clj-kondo --analysis`, and certify `100/100 (Grade A+)`.
