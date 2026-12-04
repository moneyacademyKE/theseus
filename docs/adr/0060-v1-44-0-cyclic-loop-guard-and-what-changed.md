# ADR 0060 — Cyclic Ping-Pong Loop Guard, Read-Resilient Doom-Loop Breaker & Plain-English Release Notes (`v1.44.0`)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Release:** `v1.44.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`), cross-checked against 2026 open-source agent harnesses (`opencode-anti-loop`, `AgentGuard`, `agent-loop-detector`, Pydantic `DetectLoops`, Goose, Roo Code, Cline).

---

## 1. Context & Problem Statement

In autonomous coding runs, agents rarely repeat the exact same single call (`A → A → A → A`) once a 1-step repeat guard exists. Instead, they fall into two subtler failure modes widely documented across 2026 agent loop-guard harnesses (`opencode-anti-loop`, `agent-loop-detector`, `AgentGuard`, Pydantic `DetectLoops`):

1. **Read-Interleaved Failure Zombie Loops (`fail(sig X) → read_file(:ok) → fail(sig X) → read_file(:ok) → fail(sig X)`):**
   - Reading `src/bb_agent/doom_loop.clj` in full reveals lines 54–56: *any* round with `(empty? failed)` immediately resets `:streak` to `0` and `:last-key` to `nil`.
   - When an agent runs a failing command (`shell` exit 1 with failure signature `X`), reads a file (`read_file` returns `:ok`), does **not** edit anything, and runs the failing command again, `doom_loop` resets to `0` on every read round and never nudges or trips.
2. **Period-2 Alternating Ping-Pong Cycles (`A → B → A → B → A → B`):**
   - Reading `src/bb_agent/tool_repeat.clj` and `src/bb_agent/core.clj` reveals two gaps:
     - `tool-repeat/observe!` only checks 1-step consecutive equality (`(= last sig)`), so `A → B → A → B → A → B` returns `:fresh` forever.
     - `tool-repeat/create-tracker` and `observe!` were not wired into `core/run-turn!` (only `repetitive-tool-error?` and `prune-repetitive-tool-calls` were wired), leaving `seen-calls` in `core.clj` as the sole frequency guard — which takes 8–10 wasted rounds before nudging/killing a period-2 cycle.
3. **Owner-Facing Release Visibility (Absorbed Parallel Work — `bb-agent.what-changed`):**
   - A parallel session introduced `bb-agent.what-changed` (`bb what-changed`, `/what_changed` in Telegram, and idempotent once-per-version `maybe-announce!` on boot), verified and hardened here (removed duplicate `plain-lead`, eliminated silent `empty-catch` for `0/100` anti-slop, and registered `"what-changed.edn"` in `state_hygiene/durable-entries` so live state hygiene stays green).
4. **Chaos Harness LOC Headroom:**
   - `src/bb_agent/chaos_harness.clj` reached `495` LOC in `v1.43.0` (5 lines below the 500 LOC ceiling in `certification/core-new-modules`). Extracting `ops-security-probes` into `src/bb_agent/chaos_probes_ops.clj` restores ~100 LOC of headroom while expanding the suite from 55 to **57 probes**.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | `opencode-anti-loop` / `AgentGuard` / `DetectLoops` | Theseus `v1.43.0` | Theseus `v1.44.0` |
|---|---|---|---|---|
| 1-step identical tool repeat guard | `tool_repeat.rs` (nudge at 4) | State-hash repeat guard | `seen-calls` in `core.clj` + `tool_repeat.clj` | Unified + `tool-repeat` tracker wired live in `core.clj` |
| Period-2 cyclic oscillation (`A→B→A→B→A→B`) | Not built-in | Native cyclic sequence detector (`agent-loop-detector`, `opencode-anti-loop`) | **Blind** (`observe!` resets on `not= last sig`; `seen-calls` waits 8–10 rounds) | **Pure sliding-window period-2 detector** (`cycle-repeats = 3`, nudges at 6 calls) wired live in `core.clj` |
| Read-interleaved failure doom-loop (`fail→read→fail→read→fail`) | Failure-key tracking | Zero-progress / unchanged-state failure streak (`AgentGuard`, `MartinLoop`) | **Resets streak to 0 on every `:ok` read-only tool** | **Preserves streak across read-only `:ok` rounds**; resets only on mutating/non-read `:ok` |
| Plain-English release notes & once-per-version boot announce | Manual changelog | N/A | None | **`bb what-changed`, `/what_changed`, idempotent `maybe-announce!`** + `state_hygiene` allowlist |
| Chaos probe modularity (<500 LOC) | N/A | N/A | `chaos_harness.clj` at 495 LOC | Extracted `chaos_probes_ops.clj` + **57 deterministic probes** |

### 2.2 Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Mitigations |
|---|---|---|
| **Read-resilient `doom-loop/observe-results`** | Catches `fail → read_file → fail → read_file → fail` zombie loops immediately (nudge at 2, trip at 3) without wasting 10+ rounds. | Risk: legitimate `fail → read → edit → shell(:ok)` flow. Mitigation: any non-read-only `:ok` tool (`write_file`, `edit_file`, `shell`, etc.) immediately resets `:streak` to `0`, so editing and re-testing works normally. |
| **Period-2 cycle detector in `tool_repeat.clj` wired into `core.clj`** | Catches `A → B → A → B → A → B` ping-pong loops on call #6 (3 full cycles) and injects a concrete strategy-shift nudge before burning budget. | Risk: false positive on legitimate `A → B → A → B` (2 cycles). Mitigation: requires **3 full consecutive cycles** (6 alternating identical-arg calls `[A B A B A B]`, with `A ≠ B`), and nudges once per cycle run rather than hard-killing. |
| **Absorb & harden `bb-agent.what-changed`** | Gives the owner 15-second plain-English release notes on Telegram/CLI and automatic once-per-version boot announcements without duplicating changelog data. | Risk: `state/what-changed.edn` failing `state-hygiene-test`. Mitigation: explicitly added `"what-changed.edn"` to `state_hygiene/durable-entries`. |
| **Extract `chaos_probes_ops.clj`** | Keeps `chaos_harness.clj` well below 500 LOC with high cohesion and clean namespace separation. | Minimal: one extra internal namespace, zero new `bb.edn` dependencies. |

### 2.3 Complexity vs. Utility Matrix

| Candidate | Implementation Complexity | Runtime Overhead | Autonomy / UX Utility | Verdict |
|---|---|---|---|---|
| Read-resilient `doom-loop` (preserve streak on read-only `:ok`) | Very Low (~15 LOC) | 0ms (set lookup) | **High** (closes #1 real-world zombie loop) | **Ship now** |
| Period-2 cyclic detector in `tool_repeat.clj` + live `core.clj` wiring | Low (~45 LOC) | 0ms (8-item vector window) | **High** (catches `A→B→A→B→A→B` ping-pong) | **Ship now** |
| Secondary LLM `LoopJudge` model (Pydantic pattern) | High | High latency + extra LLM tokens | Medium | **Defer** (violates 0ms deterministic preference) |
| Absorb & harden `bb-agent.what-changed` + `state_hygiene` | Low (already built, ~12 LOC hardening) | 0ms | **High** (delightful owner UX) | **Ship now** |
| Extract `chaos_probes_ops.clj` + 2 new probes (57 total) | Low | <5ms | **High** (sustains <500 LOC ceiling + chaos proof) | **Ship now** |

---

## 3. Decision & Implementation Plan

1. **`src/bb_agent/doom_loop.clj`:** Define `read-only-tools` (`#{"read_file" "list_files" "grep" "glob" "find_files" "search" "search_files" "read_memory" "search_memory" "web_search" "browser_read"}`). In `observe-results`, when `(empty? failed)` and every tool result in the round is read-only (and `seq tool-results`), preserve `:last-key` and `:streak` unchanged; otherwise reset to `nil`/`0`.
2. **`src/bb_agent/tool_repeat.clj` & `src/bb_agent/core.clj`:** Extend `create-tracker` / `observe!` with a bounded `:history` window (last 8 signatures) and period-2 alternating cycle detection (`[A B A B A B]` with `A ≠ B`, default `cycle-repeats = 3`), emitting `{:verdict :nudge-now :pattern :cycle-2 :count 3 :nudge ...}` once per cycle run. Wire a per-turn `tool-repeat` tracker into `core/run-turn!` so cycle nudges are injected into `messages` on the next round and reset on fallback promotion.
3. **`src/bb_agent/what_changed.clj` & `src/bb_agent/state_hygiene.clj`:** Absorb verified parallel-session `what-changed` feature, fix duplicate `plain-lead` and `empty-catch`, and register `"what-changed.edn"` in `state_hygiene/durable-entries`.
4. **`src/bb_agent/chaos_probes_ops.clj` & `src/bb_agent/chaos_harness.clj`:** Extract `ops-security-probes` into `chaos_probes_ops.clj`, add `:doom-loop-survives-read-only-interleaving` and `:tool-repeat-detects-period-2-cycle` (**57 probes** total), and pin in `test/bb_agent/chaos_certification_test.clj`.
5. **Red/Green TDD:** Add `test/bb_agent/v144_cyclic_loop_guard_test.clj` (unit + live `core/run-turn!` integration + `state_hygiene` check), confirm red before implementation, confirm green + full bare verification sweep + `bb certify` (`100/100 Grade A+`).
