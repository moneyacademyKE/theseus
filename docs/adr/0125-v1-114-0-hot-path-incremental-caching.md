# ADR 0125 — Hot-Path Incremental EDNL Caching, Brain-Hints Corpus Cache & Zero-Subprocess Goal Health (`v1.114.0`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Pillar:** Pillar A — Speed & Hot-Path Profiling
- **Benchmark Bar:** OpenCrabs (plus Pi `pi-coding-agent` and OpenCode for contrast; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

---

## 1. Empirical Baseline (Measured on Live `/Users/moe/theseus` State)

Profiling live hot paths against real production state (`1.73 MB` `state/knowledge-usage.ednl`, `56` `brain/knowledge/*.md` pages, `38` `goals/*` workspaces) revealed three dominant O(N) / subprocess bottlenecks:

| Hot Path | Live Callers | Measured Baseline (avg) | Root Cause |
|---|---|---:|---|
| `knowledge-usage/hits` | `brain-hints/hints-for` (every tool miss), `knowledge/prune` | **113.41 ms** | Re-slurps & `edn/read-string`s entire 1.73 MB `knowledge-usage.ednl` on every call |
| `brain-hints/hints-for` | `autonomy_wiring` / tool miss recovery | **117.67 ms** | Calls uncached `ku/hits` (113 ms) + re-slurps/lowercases all 56 `brain/knowledge/*.md` files (~4.3 ms) |
| `goal.health/audit-goals` | `bb doctor`, daemon boot health check | **639.77 ms** | Spawns 2 `git` subprocesses per workspace (`76` `fork/exec` calls for 38 workspaces) |
| `policy/scan-secrets` (4 KB) | Output Secret Firewall | 0.010 ms | Already prefilter-optimized (no work needed) |
| `security/scan-injection` (4 KB) | Untrusted tool sanitization | 0.149 ms | Already prefilter-optimized (no work needed) |

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison vs OpenCrabs, Pi & OpenCode

| Capability | OpenCrabs (Bar) | Pi (`pi-coding-agent`) | OpenCode | Theseus (Before `v1.114.0`) | Theseus (`v1.114.0` Target) |
|---|---|---|---|---|---|
| **Usage/telemetry aggregation on hot path** | Embedded SQLite indexed lookup (`<1 ms`) | Minimal local session index | Daemon-cached state | Full-file 1.73 MB EDNL re-parse (`113.4 ms`) | Incremental `RandomAccessFile` byte-offset + `(size, mtime)` cache (`<0.1 ms` warm, O(delta) on append) |
| **Knowledge / hint corpus lookup** | Pre-indexed in-memory / SQLite FTS | Small 4-tool core, minimal disk reads | Background daemon index | Re-slurps & lowercases all 56 `.md` files per miss (`~4.3 ms`) | `(path, mtime, size)` signature-keyed in-memory corpus cache (`<0.3 ms` warm) |
| **Workspace health / git HEAD check** | Direct filesystem / libgit2 (0 forks) | Direct fs checks | Daemon-cached repo state | 2 `git` subprocesses per workspace (`639.8 ms` for 38 ws) | Pure-filesystem `.git/HEAD` + `packed-refs` reader (0 subprocesses, `<10 ms`) |
| **Runtime dependencies** | Single compiled Rust binary | Node/TS | Bun daemon | Zero new deps (Babashka) | Zero new deps (pure Babashka + JDK `RandomAccessFile`) |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| **Incremental EDNL byte-offset cache (`knowledge_usage.clj`)** | `~1,000×+` warm speedup; O(delta) on append; zero extra disk writes or SQLite migration | Truncation/rotation could leave stale offset; mid-line partial write | Compare `(size, mtime)`: if `size < cached-size` or path differs, full reset from offset 0; ignore unparseable trailing fragment safely |
| **Corpus signature cache (`brain_hints.clj`)** | Eliminates 56 `slurp` + `str/lower-case` calls per tool miss; auto-invalidates on any add/edit/delete | Small in-memory footprint (~300 KB for 56 pages) | Bounded to current `brain/knowledge` dir; invalidated immediately when `(mapv (juxt str mtime size) files)` changes; isolated per `config/home` |
| **Pure-fs `.git/HEAD` check (`goal/health.clj`)** | Eliminates 76 `fork/exec` syscalls during `bb doctor` & daemon boot (`~60×+` speedup) | Must handle normal `.git` dir, `.git` gitdir file (worktrees), symbolic `ref:`, detached SHA, and `packed-refs` | Support all 4 git layouts explicitly; verify 100% parity against `goal.git/git-repo?` + `goal.git/has-head?` on all 38 live workspaces + unit tests |

### Complexity vs Utility Matrix

| Candidate | Implementation Complexity | Utility / Speedup | False-Positive / Correctness Risk | Verdict |
|---|---|---|---|---|
| Incremental EDNL byte-offset cache (`knowledge_usage.clj`) | Low (~45 LOC, `defonce` atom + `RandomAccessFile`) | **Very High** (`113 ms → <0.1 ms` on every tool miss) | Low (verified parity with full `load-events`) | **SHIP** |
| Corpus signature cache (`brain_hints.clj`) | Low (~20 LOC, `defonce` atom keyed by dir + file sig) | **High** (`118 ms → <1 ms` end-to-end `hints-for`) | Very Low (exact mtime+size invalidation) | **SHIP** |
| Zero-subprocess `.git/HEAD` inspection (`goal/health.clj`) | Low (~35 LOC, pure fs read of `.git/HEAD` + `packed-refs`) | **Very High** (`640 ms → <10 ms` on every `bb doctor` / boot) | Low (parity-tested vs `git rev-parse`) | **SHIP** |
| SQLite migration for `knowledge-usage.ednl` | High (schema, locking, pod startup overhead) | Medium (slower cold start than byte-offset cache) | Medium | **REJECT** (Rich Hickey: don't add a second store when an O(delta) pure reader over the existing append-only log solves it cleanly) |

---

## 3. Actionable Recommendation

Ship all three zero-dependency Pillar A optimizations together in `v1.114.0`:
1. `src/bb_agent/knowledge_usage.clj`: `defonce` per-path `(size, mtime)` + `RandomAccessFile` byte-offset incremental aggregator, keeping `(aggregate events)` pure and exposing `(clear-cache!)`.
2. `src/bb_agent/brain_hints.clj`: `defonce` corpus cache keyed by `[dir files-sig]` storing pre-slurped `{:name :text :lt}`.
3. `src/bb_agent/goal/health.clj`: pure-filesystem `git-head-present?` handling `.git` dirs, `.git` gitdir files (worktrees), symbolic refs, detached SHAs, and `packed-refs` with zero subprocess forks.
4. Pin with Red/Green TDD (`test/bb_agent/v1114_hot_path_caching_test.clj`) + 2 deterministic `bb chaos` probes (`184 → 186` probes).

## 4. Empirical Before / After Receipts

Measured on live `/Users/moe/theseus` state (`1.73 MB` `knowledge-usage.ednl`, `56` `brain/knowledge/*.md` pages, `38` live `goals/*` workspaces):

| Hot Path | Before (avg) | After (avg) | Speedup | Parity Check |
|---|---:|---:|---:|---|
| `knowledge-usage/hits` (warm) | `113.406 ms` | **`0.012 ms`** | **`9,450×`** | Exact parity with `(ku/aggregate (ku/load-events))` across load, append delta, truncation reset, and home isolation |
| `brain-hints/hints-for` (warm) | `117.672 ms` | **`2.665 ms`** | **`44.2×`** | Exact live invalidation on add/edit/delete |
| `goal.health/audit-goals` (38 ws) | `639.771 ms` | **`7.298 ms`** | **`87.7×`** | **`0/38` mismatches** vs `git rev-parse --is-inside-work-tree` + `git rev-parse --verify HEAD` |
