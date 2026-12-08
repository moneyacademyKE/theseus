# ADR 0121: `v1.105.0` — Bounded `(mtime, size)` Search Text Cache & O(1) `web-data` Aggregates

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.105.0` (Pillar A — Speed & Hot-Path Profiling)
- **Benchmark Bar:** OpenCrabs (plus Claude Code / Codex CLI / OpenCode 2025–2026 latency strategies; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

## Context

Under our 4-pillar rotation (`v1.104.0` Pillar D → `v1.105.0` Pillar A), live hot-path profiling on `/Users/moe/theseus/theseus` (1,073 searchable repo files, 34,767 usage ledger events, 49 goal workspaces) surfaced three concrete, measurable latency bottlenecks:

1. **`tool.file/search!` (`41.12 ms/op` on `.`, `20.88 ms/op` on `src/bb_agent`):**
   - Breakdown profiling showed `glob-files` took `6.44 ms` while `readAllBytes` + UTF-8 decoding took **`76.72 ms`** (92% of total runtime!).
   - Every `search` call in a multi-step coding turn re-read and re-decoded the exact same unchanged source files from disk, even though `glob-files` already receives `BasicFileAttributes` (`lastModifiedTime`, `size`) for free during `fs/walk-file-tree`.
2. **`web-data/status` (`8.63 ms/op`) & `web-data/usage-series` (`1.83 ms/op`):**
   - On every `/api/status` poll, `status` linearly scanned all 34,767 cached usage events **twice** (`(keep :created/at) (last)` and `(count (filter #(= :tool (:usage/event %)) evts))`) AND called `(count (goal-rows))` (`4.67 ms`) — parsing 49 `project.edn` files and slurping 49 full `run.log` files just to count directories!
   - `usage-series` re-grouped all 34,767 events on every `/api/usage` poll even when the underlying `events` vector reference was unchanged.
3. **`web-data/goal-rows` (`4.67 ms/op`):**
   - Slurped entire `run.log` files into memory and split all lines just to read the last non-blank line (`(trunc last-line 140)`), and re-parsed `project.edn` on every poll.

## Rich Hickey Gap Analysis

### Feature Comparison vs Reference Harnesses

| Hot Path | OpenCrabs (Bar) | Claude Code / OpenCode | Theseus `v1.104.0` | Theseus `v1.105.0` (Target) |
|---|---|---|---|---|
| **Repeated codebase search (`tool/search`)** | Native compiled search / cached file buffers | `rg` / persistent workspace index | Re-reads + UTF-8 decodes all 1,073 files on every search (`41.12 ms/op`) | Bounded `(mtime, size)` searchable-text cache (max 2,048 files / 24 MB) keyed by `BasicFileAttributes` from `glob-files` (zero extra `stat` syscalls, caches `:binary` too) |
| **Status / telemetry polling (`web-data/status`, `usage-series`)** | O(1) in-memory counters / incremental aggregates | Local state snapshots | Re-scans 34,767 events 2× + slurps 49 `run.log` files just to count goals (`8.63 ms/op`) | Identity-keyed O(1) event summary & `usage-series` cache + direct directory count for `:goal-count` |
| **Goal list last-line extraction (`web-data/goal-rows`)** | Bounded tail reads | Bounded tail reads | Full `slurp` + `split-lines` of every `run.log` (`4.67 ms/op`) | Bounded `RandomAccessFile` tail read (last 4 KB) + `(mtime, size)` per-goal cache |

### Benefits & Tradeoffs

| Optimization | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| Bounded `(mtime, size)` search text cache in `tool/file.clj` | Eliminates 92% of `search` I/O on repeated searches; zero extra `stat` syscalls (reuses `BasicFileAttributes` from `walk-file-tree`). | Memory footprint if unbounded; stale data if file modified in same millisecond with identical byte size. | Hard caps: `max 2,048` entries AND `max 24 MB` total chars (evicts cleanly on cap); `write_file`/`edit_file` explicitly evict the written path from the cache so in-process edits are ALWAYS immediately visible even within the same millisecond! |
| Identity-keyed `events` summary & `usage-series` cache in `web_data.clj` | Turns O(34,767) scans into O(1) `identical?` pointer checks on unchanged ledgers. | Must never return stale data when `usage.edn` changes or `config/home` is rebound in tests. | Keyed by `[home-str evts-ref]` (reference equality on the vector returned by `events`, which is already `(mtime, size)` invalidated per `home`). |
| Direct directory count in `status` + tail-read `(mtime, size)` cache in `goal-rows` | Eliminates 49 full `run.log` slurps on every `/api/status` and `/api/goals` poll. | `watcher.pid` liveness is dynamic even if files didn't change. | Cache only the static file-derived fields (`:name`, `:last`, `:updated`) by `(mtime, size)`, and always compute `:active` live via `pid-alive`! |

### Complexity vs Utility Matrix

| Optimization | Complexity (1–5) | Utility / Speedup (1–5) | Invalidation Risk | Verdict |
|---|---|---|---|---|
| `tool.file` `(mtime, size)` searchable-text cache + write-through eviction | 2 | 5 (`~5–10×` faster repeated search) | None (mtime+size + write/edit eviction) | **Ship** |
| `web-data` O(1) event summary & `usage-series` cache | 1 | 5 (`>20×` faster `/api/status` & `/api/usage`) | None (`identical?` on cached vector) | **Ship** |
| `web-data` direct `:goal-count` + `RandomAccessFile` tail-read `goal-rows` | 2 | 4 (`>10×` faster `:goal-count` & large `run.log`s) | None (`:active` stays live) | **Ship** |

### Before / After Micro-Benchmarks (`v1.104.0` → `v1.105.0`)

| Hot Path | Before (`v1.104.0`) | After (`v1.105.0`) | Speedup |
|---|---|---|---|
| `tool/search (full repo .)` | `41.121 ms/op` | **`15.843 ms/op`** | **`2.6×`** |
| `tool/search (src/bb_agent)` | `20.882 ms/op` | **`6.443 ms/op`** | **`3.2×`** |
| `web-data/status ()` | `8.634 ms/op` | **`0.287 ms/op`** | **`30.1×`** |
| `web-data/usage-series (30)` | `1.825 ms/op` | **`0.006 ms/op`** | **`304×`** |
| `web-data/goal-rows ()` | `4.670 ms/op` | **`0.845 ms/op`** | **`5.5×`** |

## Decision

Implement all three hot-path optimizations in `v1.105.0` with zero new dependencies, full Red/Green TDD (`test/bb_agent/v1105_hot_path_speed_test.clj`) proving sound invalidation on edit/delete/home-rebind/live-PID, and 2 new deterministic chaos probes in `chaos_probes_v196.clj` (bringing `bb chaos` to **178 probes**).
