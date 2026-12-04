# ADR 0059 — `v1.43.0`: Bounded Schedule Run-Log Retention, Cron Missed-Run Grace Windows & Malformed JSON Tool-Args Auto-Healer

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.43.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source agent schedulers & tool-call recovery harnesses (`Cordis`, `SteadyCron`, `json-repair` / `repairToolCall`) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 harness research on **Cron Missed-Run Grace Windows** and **Layer-2 Malformed JSON Tool-Call Recovery** paired with full reads of `src/bb_agent/schedule.clj`, `src/bb_agent/tool_name_heal.clj`, and `src/bb_agent/tool.clj` surfaced three concrete gaps:

1. **Unbounded `schedule-runs.edn` Growth (`schedule.clj`):** `append-run-log!` appended every cron tick forever without retention, causing `schedule-runs.edn` to grow without bound over months of hourly/5-minute daemon ticks. Naive tail truncation would risk dropping the last-run cursor for infrequent weekly/monthly schedules, so trimming must always preserve the most recent entry per `:schedule/id`.
2. **Unbounded Cron Missed-Run Window (`schedule.clj`):** `cron-due?` scanned every minute from `(last-run, now]`. After multi-day laptop sleep, scanning tens of thousands of minutes stalls ticks and fires stale missed runs; adding optional `:grace-minutes` (`:schedule/grace-minutes`) clamps the catch-up window cleanly.
3. **Stringified / Malformed JSON Tool-Call Arguments (`tool_name_heal.clj` + `tool.clj`):** Weaker/local models occasionally emit `:tool/args` as a JSON string wrapped in markdown fences (` ```json ... ``` `) or with trailing commas (`{"path": "a.clj",}`). Healing those deterministically before dispatch prevents avoidable tool-call failures.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (`Cordis`, `SteadyCron`, `repairToolCall`) | Theseus `v1.42.0` | Gap & Impact |
|---|---|---|---|
| Bounded cron run-log retention | Rolling cap preserving per-schedule cursors | `schedule-runs.edn` grows unboundedly | Disk & parse latency grow linearly with uptime |
| Cron missed-run grace window | Clamps catch-up to configured grace window | Scans entire `(last-run, now]` window | Multi-day sleep triggers stale backfills & long scans |
| Malformed JSON tool-args auto-heal | Strips fences & trailing commas before JSON parse | `tool-name-heal` heals tool *names* only | Stringified fenced/trailing-comma `:tool/args` fail dispatch |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **`schedule/trim-run-log` (500 cap + per-ID latest preservation) & 4-arity `cron-due?` `:grace-minutes`** | O(1) bounded `schedule-runs.edn`, zero cursor loss for monthly jobs, prevents stale backfill storms after sleep | History older than 500 runs is trimmed (latest per schedule always kept) |
| **`tool-name-heal/repair-json-args` wired into `tool/heal-tool-request`** | Pure 0ms regex + `cheshire/parse-string`, zero new deps, recovers fenced & trailing-comma JSON strings cleanly | Only heals deterministic syntax quirks (never guesses semantic fields) |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| `schedule/trim-run-log` + `cron-due?` `:grace-minutes` | 1 | 5 | 5 | **SHIP in `v1.43.0`** |
| `tool-name-heal/repair-json-args` + `tool.clj` live wiring | 1 | 5 | 5 | **SHIP in `v1.43.0`** |
| Local GBNF grammar compiler | 5 | 3 | 1 | **DEFER** (requires native C++/llama.cpp runtime dep) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/schedule.clj`:**
   - Add `max-run-log-entries` (`500`) and pure `trim-run-log [entries max-entries]` preserving the latest entry per `:schedule/id`; wire into `append-run-log!`.
   - Extend `cron-due?` with 4-arity `([expr last-run now {:keys [grace-minutes]}])` clamping `from` to `(- now grace-minutes)` when `grace-minutes` is positive; wire `:schedule/grace-minutes` in `due-schedules`.
2. **`src/bb_agent/tool_name_heal.clj` + `src/bb_agent/tool.clj`:**
   - Add pure `repair-json-args [raw]` stripping markdown fences and trailing commas before `cheshire.core/parse-string` (returning parsed map or `nil`).
   - Wire into `tool/heal-tool-request` when `(:tool/args request)` is a string.
3. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v143_schedule_json_heal_test.clj`:**
   - Expand chaos suite from 53 to **55 probes** (`:schedule-run-log-trim-preserves-cursors`, `:tool-json-args-auto-heal`).
