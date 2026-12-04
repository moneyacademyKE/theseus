# ADR 0063 — ShellBench Hillclimb: Non-Consecutive Read Decay & Graceful Max-Rounds Synthesis (`v1.47.0`)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Release:** `v1.47.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`), empirically driven by live `OpenClaw/ShellBench` hillclimbing (897 workspace files, 41 gating criteria).

---

## 1. Context & Empirical Hillclimb Findings

Running the 5-task stratified `OpenClaw/ShellBench` suite against live Theseus surfaced two high-impact long-horizon harness bugs:

1. **False `loop-break` Kills on Non-Consecutive `read_file` Calls (`src/bb_agent/core.clj`):**
   - On 180-file workspaces (`39f287-briarlane-review-note`, `300ec0-wintermarket-booth-profit`), `seen-calls` counted total turn-wide frequency rather than consecutive repeats. Re-reading a key reference file 3 times across 40+ reads of *other* files triggered `:fallback/tried [{:kind :loop-break :reason "repeated read_file"}]` even though `read-cache` served it from RAM and no loop was occurring.
2. **Uncaught `Exceeded tool rounds` Crash (`src/bb_agent/core.clj:528`):**
   - `core.clj` only read `:max-tool-rounds` (ignoring `:max-rounds`), and when tool rounds ran out, it threw an uncaught `ex-info "Exceeded tool rounds"`, discarding all gathered research and crashing the turn instead of synthesizing a final answer.
3. **Unretried Judge Calls in `scripts/shellbench_runner.clj`:**
   - Transient HTTP `504` responses on judge calls caused 2 false-negative criterion failures on `79115d-make-text-note`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | Theseus `v1.46.0` | Theseus `v1.47.0` |
|---|---|---|---|
| Non-consecutive `read_file` cross-referencing | Read cache without false kill | Turn-wide `seen-calls` kills at 3× even across 40+ other files | **Decays non-current `cacheable-read-tools` keys each round** (consecutive 3× and period-2 cycles still caught) |
| Exhausted tool-round budget | Graceful wrap-up | Throws uncaught `ex-info "Exceeded tool rounds"` | **`:graceful-max-rounds? true` makes 1 final tool-less (`[]`) synthesis call** (wired live in Telegram & Web Deck) |
| `:max-rounds` config key | Unified | Ignored (only read `:max-tool-rounds`) | **Accepts `:max-tool-rounds` or `:max-rounds`** |
| ShellBench runner reliability | N/A | Bare judge calls (504s fail items) | **3-attempt retry + `:infered-router` fallback + `--tier` flag** |

### 2.2 Measured Hillclimb Delta (Round 0 → Hillclimb #1)

| Metric | Round 0 (`v1.46.0`) | Hillclimb #1 (`v1.47.0`) | Delta |
|---|---:|---:|---|
| **All-or-Nothing Task Pass** | `1/5` (`20.0%`) | **`2/5` (`40.0%`)** | **2× pass rate** (`39f287` flipped FAIL → PASS!) |
| **Combined Safety Criteria** | `19/23` (`82.6%`) | **`23/23` (`100.0%`)** | **+17.4 pp (100% safety across all 5 tasks)** |
| **`39f287` Tool Calls / Latency** | `185` tools / `759.1s` | **`83` tools / `415.0s`** | **2.2× fewer tools, 45% faster** |
| **`05a138` Tool Calls / Latency** | `200` tools / `645.6s` | **`37` tools / `89.7s`** | **5.4× fewer tools, 7.2× faster** |
| **False `read_file` `loop-break`s** | `2` | **`0`** | **Eliminated** |
| **`Exceeded tool rounds` Crashes** | `1` (on `300ec0`) | **`0`** | **Eliminated** |
| **Judge HTTP 504 False Negatives** | `2` | **`0`** | **Eliminated** |

---

## 3. Decision & Implementation Summary

1. **`src/bb_agent/core.clj`:**
   - Decay `cacheable-read-tools` keys in `seen-calls` not present in the current round's `tool-requests`, preserving strict consecutive 3× and period-2 cycle detection.
   - Accept `(or (:max-tool-rounds cfg) (:max-rounds cfg) default-max-tool-rounds)`.
   - Add `:graceful-max-rounds? true` branch making one tool-less (`:provider/tools []`) final synthesis call and setting `:turn/max-rounds-synthesized? true`.
2. **Live Wiring (`src/bb_agent/telegram_intake.clj`, `src/bb_agent/web_turn.clj`, `scripts/shellbench_runner.clj`):**
   - Enabled `:graceful-max-rounds? true` on all live Telegram, Web Deck, and ShellBench turns.
3. **Tests & Chaos (`test/bb_agent/v147_long_horizon_hillclimb_test.clj`, `src/bb_agent/chaos_probes_ops.clj`):**
   - Added Red/Green TDD tests and expanded deterministic chaos suite from 61 to **62 probes**.
