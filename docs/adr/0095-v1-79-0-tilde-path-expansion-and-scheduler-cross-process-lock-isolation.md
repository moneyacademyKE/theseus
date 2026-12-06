# ADR 0095 — Tilde (`~`) Home Expansion Across File/Path Tools & Scheduler Cross-Process Overlap Lock + Fault Isolation (`v1.79.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing (live bug fix first + scheduler durability; following Pillar B in `v1.78.0`)
- **Benchmark Bar:** OpenCrabs + production agent schedulers (`nyx-builds/agent-scheduler`, `OrlojHQ/orloj`; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement (Including Live Production Incident)

1. **Live Production Bug — `~` paths created a literal `./~/` directory inside the repo (`bb-agent.tool.path`):**
   - On `2026-12-07 01:50`, a live scheduled agent turn wrote `~/theseus/QCOM_Deep_Report.md`, which created `/Users/moe/theseus/theseus/~/theseus/QCOM_Deep_Report.md` (an untracked literal `~/` folder inside the git repo!).
   - Root cause: `tool.clj` intentionally skips prepending `:cwd` when a path starts with `"~"`, expecting `tool/path.clj` to expand it — **but `checked-read-path`, `checked-write-path`, and `safe-canonical` in `tool/path.clj` never called `fs/expand-home`!**
   - Secondary impact: `protected-secret-path?` and `protected-write-path?` also saw `"~/.ssh/id_ed25519"` as `<cwd>/~/.ssh/id_ed25519` instead of `$HOME/.ssh/id_ed25519`.

2. **Scheduler lacks cross-process overlap locking & per-schedule fault isolation (`bb-agent.schedule`):**
   - `queue-brake/try-acquire!` only guards against concurrent runs inside a **single** JVM process. When `launchd` (`com.theseus.schedule-tick`) spawns a fresh `bb` process every minute while a slow LLM/command schedule is still running, the second process can double-fire the same schedule.
   - `run-all-schedules!` mapped `run-schedule!` without per-item exception isolation: if schedule #1 throws an unhandled exception, schedules #2..N in the same tick never run.

### Feature Comparison Table

| Capability | Theseus (`v1.78.0`) | Production Harnesses / Schedulers | Gap & Impact |
|---|---|---|---|
| **Tilde (`~` / `~/`) expansion in file & path guards** | Missing — creates literal `./~/` in cwd & misses `~/.ssh/*` check | Expanded consistently at the path boundary | **Critical (live bug):** stops `./~/` repo pollution and closes `~/` path-guard mismatch |
| **Cross-process per-schedule overlap lock** | In-process atom only (`schedule-brake`) | Atomic `CREATE_NEW` lockfile + PID liveness (`ProcessHandle/of`) with stale-lock auto-reclaim | **High:** stops `launchd` tick overlap double-fires and recovers cleanly from crashes |
| **Per-schedule fault isolation in `run-all-schedules!`** | Uncaught throw aborts remaining due schedules | Each schedule isolated in `try`/`catch`; logs `:status :failed` and continues tick | **High:** one broken schedule never starves all other scheduled jobs |

### Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **`expand-tilde` in `tool/path.clj`** | Fixes `read_file`, `write_file`, `edit_file`, `search`, `list_files`, `protected-secret-path?`, and `protected-write-path?` in one cohesive place | Only expands exact `"~"` or leading `"~/"` (never `~otheruser` or mid-path `~`), avoiding false rewrites on filenames containing `~` (e.g. `backup~`). |
| **Atomic `CREATE_NEW` schedule lockfile + `ProcessHandle/of` stale reclaim** | Zero-dependency cross-process mutual exclusion under `<home>/state/schedule-locks/<safe-id>.lock`; dead PIDs auto-reclaimed on next tick | Added `"schedule-locks"` to `state_hygiene.clj` allowlist; always released in `finally`. |
| **Fault-isolated `run-all-schedules!`** | Remaining due schedules still execute when one throws; failure recorded in `schedule-runs.edn` | Preserves return shape (vector of per-schedule result maps). |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Reliability Utility | Risk | Decision |
|---|---|---|---|---|
| `expand-tilde` in `tool/path.clj` | Trivial (~6 LOC) | **Critical (fixes live `./~/` bug + `~/` secret guard)** | **Zero** | **Ship in `v1.79.0`** |
| Cross-process `CREATE_NEW` schedule lock + `ProcessHandle` stale reclaim | Low (~40 LOC) | **High** | **Zero** | **Ship in `v1.79.0`** |
| Per-schedule `try`/`catch` isolation in `run-all-schedules!` | Trivial (~10 LOC) | **High** | **Zero** | **Ship in `v1.79.0`** |

---

## 2. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v179_tilde_expansion_and_schedule_lock_isolation_test.clj`):**
  1. `checked-read-path`, `checked-write-path`, `safe-canonical`, `protected-secret-path?`, and `protected-write-path?` expand `"~"` and `"~/..."` to `user.home` (without touching non-tilde paths like `foo~`).
  2. Cross-process schedule lock returns `{:status :locked}` when a live PID holds the lockfile, auto-reclaims stale lockfiles owned by a dead PID (`99999999`), and cleans up the lockfile on normal exit.
  3. `run-all-schedules!` isolates an exception thrown by schedule #1 so schedule #2 still executes and succeeds in the same tick.
- **Chaos probes (`bb-agent.chaos-probes-v178`, 124 → 126 probes):**
  - `:tool-path-expands-tilde-and-guards-home-ssh-secrets`
  - `:schedule-lock-reclaims-stale-pid-and-isolates-tick-faults`
