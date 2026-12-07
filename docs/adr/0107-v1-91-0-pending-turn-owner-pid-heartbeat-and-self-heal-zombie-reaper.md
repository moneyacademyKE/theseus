# ADR 0107 — Pending-Turn Owner PID + Semantic Progress Heartbeat (`:updated/at-ms`) & Self-Heal Zombie-Turn Reaper (`v1.91.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.91.0`
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 distributed agent lease/heartbeat reaper patterns: `kodus-ai`, `a2a-python`, Airflow `scheduler_zombie_task_threshold`)

---

## 1. Live Ground-Truth Trigger

During the `v1.91.0` runtime health audit on `/Users/moe/theseus`:

- `state/pending-turns.edn` held a **2-hour-old zombie entry** (`telegram-1608111860`, `"/deck"`, `:started/at "2026-12-07T16:47:54Z"`) with zero tool progress since `16:47Z`.
- Because `pending_turns/record-start!` did not stamp `:owner/pid` or `:updated/at-ms`, `pending_turns/record-tool!` did not bump `:updated/at-ms`, and `self_heal` never inspected `pending-turns.edn`, zombie entries lingered for the full 6-hour `max-age-ms` window — reporting phantom in-flight turns in `doctor/runtime-health` and blocking safe daemon restarts.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | 2026 Distributed Agent Harnesses (`kodus-ai` / `a2a-python`) | Theseus `v1.90.0` (Before) | Theseus `v1.91.0` (Target) |
|---|---|---|---|---|
| **Process ownership tracking (`:owner/pid`)** | Worker owner field | `leaseOwner` PID/replica ID | Missing | `record-start!` stamps `:owner/pid` via `ProcessHandle/current` |
| **Semantic progress heartbeat (`:updated/at-ms`)** | Updated on tool step | Heartbeat extended per tool call | Only `:started/at-ms` | `record-start!` & `record-tool!` stamp `:updated/at-ms` |
| **Dead-PID + silent-hang zombie detection** | Stale reaper | Lease expiry + idle threshold | Only 6h wall-clock `max-age-ms` | `stale-entries` + `prune-stale!` detect dead `:owner/pid` & `:max-idle-ms` (30m) |
| **Boot auto-resume safety (`recoverable`)** | Recovers dead-worker turns on boot | Re-queues crashed worker work | Recovers `< 6h` & `< max-resumes` | Preserved: `recoverable` still recovers dead-PID turns on boot! |
| **`self-heal` integration** | Included in doctor/heal | Watchdog sweeper | Blind to `pending-turns.edn` | `diagnose` exposes `:stale-pending-turns`; `heal! --apply` reaps `:pruned-pending-turns` |

### 2.2 Benefits & Tradeoffs

- **Separates boot recovery from runtime zombie reaping:** On daemon boot, `recoverable` intentionally keeps dead-PID entries within `max-age-ms` so crashed turns auto-resume. During steady-state runtime, `self-heal` (`bb heal`) detects both dead-PID orphans and turns silent for >30 min (`default-pending-turn-idle-ms`) and reaps them cleanly on `--apply`.
- **In-process `ProcessHandle/of` liveness:** Zero subprocess forks (`<0.01 ms`), matching `web_data.clj` (ADR 0093) and `schedule.clj` (ADR 0095).
- **Zero new `bb.edn` dependencies** (Rule 19).

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Operational Utility | Risk | Verdict |
|---|---|---|---|---|
| Stamp `:owner/pid` + `:updated/at-ms` in `pending_turns.clj` | Minimal (~6 LOC) | High (semantic liveness & PID ownership) | Zero (additive keys) | **Ship** |
| `stale-entries` + dead-PID / `:max-idle-ms` check in `prune-stale!` | Low (~26 LOC) | High (closes 6h phantom-turn stall) | Zero (`recoverable` untouched) | **Ship** |
| Wire `:stale-pending-turns` / `:pruned-pending-turns` into `self_heal.clj` | Minimal (~14 LOC) | High (visible in `bb heal` dry-run & `--apply`) | Zero | **Ship** |

---

## 3. Actionable Recommendation

Implement in `src/bb_agent/pending_turns.clj` and `src/bb_agent/self_heal.clj` via Red/Green TDD (`test/bb_agent/v191_pending_turn_heartbeat_and_zombie_reaper_test.clj`), expand `bb chaos` from **148 → 150 probes** (150-probe milestone!), and certify `v1.91.0` (`100/100`).
