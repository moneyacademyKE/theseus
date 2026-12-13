# ADR 0127 — Write-Ahead Terminal Persistence in Web Turn Lane, Outbox Idempotency Keys & Self-Heal DLQ Purge (`v1.116.0`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing
- **Benchmark Bar:** OpenCrabs (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

---

## 1. Live Friction & Defect Class Identified

1. **Web Turn Lane Persistence-After-Visibility Race (`src/bb_agent/web_turn.clj:74-80`):**
   - `terminal!` previously executed `(apply job-update! id assoc kvs)` *before* `(persist-lane!)`.
   - Any reader polling `(job-view id)` (SSE client, shutdown hook, or `e2e.web-test/jobs-persist-and-recover-honestly`) could observe `:status :done` while `lane/persist!` was still writing `state/web-lane.edn` on the worker thread — causing stale reads or trailing overwrites of subsequent recovery state.
   - **Defect class:** Publish-before-persist on durable state transitions.
2. **Missing Operator DLQ Purge (`src/bb_agent/outbox.clj`, `src/bb_agent/self_heal.clj`):**
   - Live `/Users/moe/theseus/state/outbox/dead/` held 2 unreplayable `chat 123` dead-letters, keeping `doctor/runtime-health` permanently in `⚠️` (`ok?: false`) because `bb heal` only supported `--replay-dead` (which loops bogus chats right back to `dead/`) and 14-day TTL `prune-dead!`, with no `--purge-dead` operator escape hatch.
3. **Duplicate Pending Enqueue Without Idempotency (`src/bb_agent/outbox.clj:39-54`):**
   - Crash-resumes or retried callers calling `outbox/enqueue!` with the same logical intent created duplicate pending `.edn` files when no `:idempotency-key` dedup existed.

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison vs OpenCrabs

| Capability | OpenCrabs (Bar) | Theseus (Before `v1.116.0`) | Theseus (`v1.116.0` Target) |
|---|---|---|---|
| **Terminal state write-ahead ordering** | SQLite commit before in-memory visibility | `swap! jobs` `:done` *before* `lane/persist!` (race window) | Compute next snapshot → `lane/persist!` FIRST → `swap! jobs` (WAL invariant) |
| **Outbox idempotent enqueue** | Idempotency keys prevent duplicate side effects on retry/resume | Every `enqueue!` creates a new UUID file | Optional `:idempotency-key` deduplicates against pending outbox and returns existing `id` |
| **Operator DLQ purge** | Structured DLQ inspection & purge | Only `--replay-dead` or 14-day TTL | `outbox/purge-dead!` (supports dry-run + optional `:reason-substring`) + `bb heal --apply --purge-dead` |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| **WAL ordering in `web_turn/terminal!`** | Eliminates entire class of post-`:done` disk-write races; `e2e.web-test` recovery is 100% deterministic | Adds ~1–2 ms disk fsync latency before SSE sees `:done` | Acceptable and strictly required for honest durability; `persist!` stays wrapped so disk fault never strands a job in `:running` |
| **`outbox/enqueue!` `:idempotency-key` dedup** | Zero duplicate outbound messages on crash-resume or retry when key is provided | Scans `pending` only when `:idempotency-key` is non-blank | Zero cost when `:idempotency-key` is absent; pending queue is tiny (typically 0–5 files) |
| **`outbox/purge-dead!` + `bb heal --purge-dead`** | Clean, auditable operator purge of terminal/bogus dead-letters; supports dry-run and substring filtering | Destructive when `--apply --purge-dead` is explicitly passed | Opt-in flag only (never runs on bare `bb heal --apply`); dry-run reports exact matched count first |

### Complexity vs Utility Matrix

| Candidate | Implementation Complexity | Reliability Utility | Risk | Verdict |
|---|---|---|---|---|
| WAL persist-before-publish in `web_turn/terminal!` | Very Low (~10 LOC) | **Very High** (eliminates real race condition) | None | **SHIP** |
| Optional `:idempotency-key` dedup in `outbox/enqueue!` | Low (~12 LOC) | **High** (idempotent crash-resume delivery) | Zero when omitted | **SHIP** |
| `outbox/purge-dead!` + `bb heal --purge-dead` | Low (~35 LOC) | **High** (restores live `runtime-health` to `ok?: true`) | Opt-in only | **SHIP** |

---

## 3. Actionable Recommendation

Ship all three zero-dependency Pillar C reliability upgrades in `v1.116.0`, pinned with Red/Green TDD (`test/bb_agent/v1116_wal_and_outbox_resilience_test.clj`) and 2 deterministic `bb chaos` probes (`188 → 190` probes), then run `bb heal --apply --purge-dead` to restore live `runtime-health` to `ok?: true`.
