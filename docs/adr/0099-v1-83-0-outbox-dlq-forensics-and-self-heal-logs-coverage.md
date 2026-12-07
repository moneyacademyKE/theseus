# ADR 0099 — Outbox Dead-Letter Forensics (`:dead/reason`, `:dead/at`, `dead-summary`) & Self-Heal `logs/*.log` Coverage (`v1.83.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.83.0`
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 durable harness patterns: `bastani-inc/atomic`, `openclaw-guardian`, Temporal DLQ patterns)

---

## 1. Live Ground-Truth Trigger

During the `v1.83.0` live runtime health audit on `/Users/moe/theseus`:

1. **247 dead-lettered outbox records lacked any failure cause on disk:** Inspecting `/Users/moe/theseus/state/outbox/dead/7c5a75cb-06cb-4867-ad72-63b1a18fa9cb.edn` (written minutes earlier at `2026-12-07T03:02:01Z`) revealed `{:id ..., :attempts 0, :method "sendMessage", ...}` with **no `:dead/reason` and no `:dead/at`**. Because `outbox/dead!` moved the raw pending file to `dead/` and printed the reason only to stdout, any daemon restart or log rotation permanently erased why each message dead-lettered.
2. **6.7 MB `logs/tunnel.log` was invisible to `bb heal`:** `self-heal/oversized-logs` only globbed `state/*.log`, completely missing `logs/*.log` where launchd daemons (`tunnel.log`, `web.log`, `cloudflared-*.log`) actually write. Furthermore, `self-heal/format-heal-report` omitted `oversized-logs` and `stale-dead-letters` from the CLI summary even when `diagnose` found them.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | Durable Harnesses (`openclaw-guardian` / Temporal DLQ) | Theseus `v1.82.0` (Before) | Theseus `v1.83.0` (Target) |
|---|---|---|---|---|
| **DLQ failure reason persisted on disk** | Structured error field in failed job record | Mandatory DLQ metadata (`reason`, `dead_at`, `attempts`) | Stdout-only (`fs/move` raw file) — lost on restart | Atomic `:dead/reason` + `:dead/at` persisted in `dead/<id>.edn` |
| **Poison-pill byte preservation** | Quarantined raw payload | Raw unparseable bytes isolated untouched | `fs/move` raw bytes | Preserved: `::poison` still uses raw `fs/move` untouched |
| **Clean DLQ replay hygiene** | Resets failure metadata on requeue | Strips DLQ markers before re-enqueue | Strips `:next-attempt/at` only | Strips `:next-attempt/at`, `:dead/reason`, `:dead/at` |
| **DLQ reason aggregation (`dead-summary`)** | Operator error grouping | Grouped DLQ counts by failure class | Only `dead-count` (opaque integer) | `outbox/dead-summary` groups counts by `:dead/reason` + `:poison` |
| **Daemon log rotation (`logs/*.log`)** | Covers all daemon log dirs | Guardian trims stdout/stderr logs in `logs/` | Only scans `state/*.log` (misses 6.7 MB `logs/tunnel.log`) | Scans both `state/*.log` and `logs/*.log` (sorted, deduped) |
| **Self-heal CLI report visibility** | Reports all actionable findings | Surfaces log & DLQ pressure | Hides `oversized-logs`, `stale-dead-letters`, `trimmed-logs`, `pruned-dead-letters` | Appends non-zero `oversized-logs`/`stale-dead-letters` (dry-run) & `trimmed-logs`/`pruned-dead-letters` (applied) |

### 2.2 Feature Differences, Benefits & Tradeoffs

1. **Atomic `:dead/reason` + `:dead/at` persistence in `outbox/dead!`:**
   - *Benefit:* Turns every dead-letter file into self-describing forensic data (Rich Hickey: "values over ephemeral side-effect logs"). Operators and `outbox/dead-summary` can immediately distinguish `terminal error: 400 message thread not found` from `gave up after 5 attempts`.
   - *Tradeoff:* One atomic temp-write + rename (`aio/write-private-file!`) + `fs/delete-if-exists` instead of a single `fs/move` on the cold failure path. Zero impact on the happy send path. Corrupt `::poison` files keep raw `fs/move` so unparseable bytes are never altered.
2. **`outbox/dead-summary` grouped diagnostics:**
   - *Benefit:* O(N) read over `dead/` only when explicitly queried (never in hot poll loops), returning `{:total N :poison M :by-reason {reason count}}` so operators can triage 247 dead letters in one line instead of grepping 247 files.
   - *Tradeoff:* Parses EDN files in `dead/` on demand; `dead-count` remains the O(1)-glob fast probe for frequent health checks.
3. **Dual-directory `oversized-logs` (`state/*.log` + `logs/*.log`) & `format-heal-report` surfacing:**
   - *Benefit:* Directly closes the live 6.7 MB `logs/tunnel.log` blindspot and makes `bb heal` truthful about both oversized logs and stale dead letters without breaking existing substring contracts.
   - *Tradeoff:* One extra `fs/glob` on `logs/*.log` during `diagnose` (<0.2 ms).

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Operational Utility | Risk / Latency Cost | Verdict |
|---|---|---|---|---|
| Persist `:dead/reason` + `:dead/at` in `outbox/dead!` | Low (~12 LOC) | High (permanent DLQ forensics) | Zero hot-path cost; poison preserved | **Ship** |
| Clean `:dead/*` on `replay-dead!` + `outbox/dead-summary` | Low (~14 LOC) | High (instant DLQ triage) | On-demand only | **Ship** |
| Scan `logs/*.log` in `self-heal/oversized-logs` | Minimal (~6 LOC) | High (catches live 6.7 MB `tunnel.log`) | <0.2 ms in `diagnose` | **Ship** |
| Surface oversized logs & stale/pruned counts in `format-heal-report` | Minimal (~10 LOC) | Medium-High (CLI observability) | Pure string formatting | **Ship** |

---

## 3. False-Positive & Regression Risk Check

- **Existing tests:** `v146_friction_fixes_test.clj` checks `(= [log-path] (:oversized-logs diag))` with a temp home containing only `state/schedule-tick.log` — remains 100% identical. `self_heal_test.clj` checks `(str/includes? (heal/format-heal-report rep) "Self-Heal")` — preserved.
- **Poison isolation:** Unparseable `.edn` files still move raw bytes intact to `dead/` and are counted under `:poison` in `dead-summary` and skipped by `replay-dead!`.
- **Zero new `bb.edn` dependencies** (Rule 19).

---

## 4. Actionable Recommendation

Implement all four cohesive changes across `src/bb_agent/outbox.clj` and `src/bb_agent/self_heal.clj` using Red/Green TDD (`test/bb_agent/v183_outbox_dlq_and_self_heal_logs_test.clj`), expand `bb chaos` from **132 → 134 probes** in `src/bb_agent/chaos_probes_v178.clj`, and verify with the full bare gate sweep + `bb certify` (`100/100`).
