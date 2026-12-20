# ADR 0224 — v2.23.0: Session Retention, GZIP Archival & Storage Budgeting (`bb sessions compact`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 / Pillar 4 — RSI & Agent Effectiveness (ported from `NousResearch/hermes-agent` `session_retention.py` / `storage_limits.py`; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Live inspection of `/Users/moe/theseus/state/sessions/` revealed `default.edn` at **121 MB** and `telegram--1004253270604-topic-1018.edn` at **27 MB** (~248 MB total), causing mega-sessions to be skipped by `session_search` and growing disk usage without bound.

## 2. Rich Hickey Gap Analysis

| Capability | Hermes Agent (`session_retention.py`) | Theseus `v2.22.0` | Theseus `v2.23.0` (`bb sessions compact`) |
|---|---|---|---|
| **Per-session size ceiling** | Yes (`storage_limits.py`) | None (`121 MB` `default.edn`) | Configurable `--max-mb` (default `8 MB`) |
| **Lossless compressed archive before trim** | SQLite rotation | None | JDK `GZIPOutputStream` → `state/sessions/archive/<name>.<ts>.edn.gz` |
| **Tail preservation** | Recent turns | N/A | Keeps newest `keep-turns` (default `40`) atomically (`0600`) |
| **Dry-run & Dream integration** | Daemon | None | `bb sessions compact --dry-run` + automatic pass inside `bb dream` |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Archive-then-atomic-trim via JDK GZIP (`session_search/compact-sessions!`)** | 1 | 5 | Zero data loss (full GZIP backup), ~10:1 disk reduction, brings mega-sessions back into `session_search` coverage | Corrupt files are skipped cleanly (`:skipped-corrupt`), never overwritten |

## 4. False-Positive & Latency Risk Check

- **Zero loss:** Writes the `.edn.gz` archive BEFORE atomically replacing the live `.edn` file.
- **Dry-run safety:** `--dry-run` reports exact candidate count and byte sizes without creating archives or touching session files.

## 5. Recommendation

Add `compact-sessions!` and `bb sessions compact [--dry-run]` to `src/bb_agent/session_search.clj`, wire into `src/bb_agent/dream.clj`, add unit tests in `test/bb_agent/session_search_test.clj`, and add deterministic chaos probe `:session-compaction-archives-gz-and-retains-newest-tail-turns` (`258/258`).
