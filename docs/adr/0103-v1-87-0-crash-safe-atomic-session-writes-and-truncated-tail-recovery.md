# ADR 0103 — Crash-Safe Atomic Session Persistence (`write-private-file!` + Separate Lockfile) & Truncated-Tail EDN Recovery (`v1.87.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Release:** `v1.87.0`
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing
- **Benchmark Bar:** OpenCrabs (plus 2025–2026 coding-agent crash-safe session persistence patterns: Claude Code / Copilot CLI JSONL torn-tail recovery)

---

## 1. Live Reliability Audit Findings

Inspecting `src/bb_agent/session.clj` in `v1.86.0` exposed two critical crash-safety and concurrency hazards on the core session persistence path:

1. **In-Place Overwrite Hazard (`channel-overwrite-all`) + Concurrent Reader Quarantine Race:**
   - `atomic-mutate-session!` locked the live `sessions/<id>.edn` file itself and overwrote it in-place (`position 0 → write → truncate → force`).
   - A `SIGKILL`, OOM kill, or power loss between `.write` and `.truncate` left `sessions/<id>.edn` half-overwritten/torn.
   - Worse, `load-turns` read `sessions/<id>.edn` **without holding `jlock`**; if a concurrent reader (e.g., Web Deck polling) observed a mid-write buffer, `load-turns` caught the EDN parse exception and **immediately ran `fs/move` to `.corrupt-<ts>`**, silently wiping the active session while the writer still held the old inode.
2. **All-or-Nothing Amnesia on Truncated Tails:**
   - Whenever a session file suffered a truncated tail (`[{:user/input "t1"} {:user/input "t2"} {:user/input "cut...`), `load-turns` discarded **all** prior completed turns and returned `[]`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | 2026 Hardened Agent Harnesses | Theseus `v1.86.0` (Before) | Theseus `v1.87.0` (Target) |
|---|---|---|---|---|
| **Crash-safe session writes** | SQLite WAL transaction | Atomic temp-write + `fsync` + `rename(2)` | In-place `FileChannel` overwrite (torn-write risk) | `aio/write-private-file!` (0600 temp + `fsync` + `ATOMIC_MOVE`) under separate `.lock` |
| **Concurrent reader isolation** | MVCC snapshot | Atomic rename guarantees complete snapshot | Unsynchronized `load-turns` can read torn bytes & quarantine live file | Readers always see complete inode; quarantine re-checks under lock |
| **Truncated-tail recovery** | WAL prefix replay | Discards torn tail, preserves all valid prefix records | All-or-nothing amnesia (`[]` on any parse error) | `recover-truncated-turns` salvages all complete leading turn maps via `PushbackReader` |
| **Corrupt corpse archival** | Preserved for inspection | Preserved | Archived to `.corrupt-<ts>` | Preserved: archived to `.corrupt-<ts>` + salvaged turns atomically persisted |

### 2.2 Benefits & Tradeoffs

- **True POSIX atomicity:** Moving the exclusive `FileChannel` lock to `state/sessions/.<safe-id>.lock` (the exact pattern already proven in `pending_turns.clj` and `schedule.clj`) lets `atomic-mutate-session!` replace `sessions/<id>.edn` via `aio/write-private-file!` (`0600` temp → `fsync` → `ATOMIC_MOVE`). Readers never observe partial bytes.
- **Zero-loss prefix salvage:** `recover-truncated-turns` uses `java.io.PushbackReader` + `clojure.edn/read` after stripping the leading `[` to salvage every valid map turn preceding a truncated tail. If 0 turns are recoverable (e.g., first turn truncated), it returns `[]` and archives `.corrupt-<ts>` (100% compatible with `e2e.session-persistence-test`).
- **Tradeoff:** One tiny hidden `.lock` file per active session in `state/sessions/` (already ignored by `.edn` globs and automatically GC'd by `self_heal.clj`'s `**/*.lock` sweeper when stale). Zero new `bb.edn` dependencies (Rule 19).

### 2.3 Complexity vs. Utility Matrix

| Change | Added Complexity | Reliability Utility | Risk | Verdict |
|---|---|---|---|---|
| Separate `.lock` + `aio/write-private-file!` in `atomic-mutate-session!` | Low (-12 LOC net by removing `channel-read-all`/`channel-overwrite-all`) | Very High (eliminates torn writes & reader-quarantine race) | Zero (reuses battle-tested `aio/with-file-lock`) | **Ship** |
| Locked double-check quarantine + `recover-truncated-turns` | Low (~24 LOC) | High (salvages completed turns from truncated tails) | Zero (backwards-compatible with 0-turn corrupt files) | **Ship** |

---

## 3. Actionable Recommendation

Implement in `src/bb_agent/session.clj` via Red/Green TDD (`test/bb_agent/v187_session_atomic_and_tail_recovery_test.clj`), expand `bb chaos` from **140 → 142 probes**, verify `e2e.session-persistence-test` + full bare gate sweep + `bb certify` (`100/100`), and ship `v1.87.0`.
