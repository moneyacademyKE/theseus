# ADR 0093 — Web Deck Snapshot Stat-Keyed Caching, In-Process `ProcessHandle` Liveness & Zero-Fork `checkout-identity` (`v1.77.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar A — Speed & Hot-Path Profiling (completing full A→B→C→D→A rotation after `v1.73.0..v1.76.0`)
- **Benchmark Bar:** OpenCrabs + low-overhead streaming agent dashboards (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Empirical Baseline Profiling (`v1.76.0`)

Profiling Theseus's hot paths on the live workspace revealed a massive, previously unseen CPU bottleneck in the Web Deck SSE broadcaster (`bb-agent.web/deck-snapshot`, invoked every `1000 ms` while any browser tab is open):

| Operation | Measured Baseline (`v1.76.0`) | Root Cause |
|---|---|---|
| **`web/deck-snapshot`** | **`938.439 ms/op`** | Burns ~94% of a CPU core continuously whenever a Web Deck tab is connected! |
| ↳ `data/status` | `341.534 ms/op` | Full `edn/read-string` of `state/usage.edn` + 2× `git rev-parse` forks + `kill -0` forks + redundant `goal-rows` scan |
| ↳ `data/tool-rows` | `280.486 ms/op` | Second full `edn/read-string` of `state/usage.edn` + full `rsi/tools-aggregate` fold |
| ↳ `data/recent-turns` | `268.583 ms/op` | Third full `edn/read-string` of `state/usage.edn` |
| ↳ `data/goal-rows` | `31.913 ms/op` | `kill -0 <pid>` subprocess fork per goal directory |
| `policy/scan-secrets(64KB)` | `13.431 ms/op` | Already optimized in `v1.72.0` |
| `shell-lexer/catastrophic?` | `0.071 ms/op` | Already fast |

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison Table

| Mechanism | Theseus (`v1.76.0`) | Production Local Dashboards | Gap & Impact |
|---|---|---|---|
| **State EDN reading (`usage.edn`, `schedule-runs.edn`, `session-summaries.edn`)** | Re-slurps and re-parses full EDN 3× per second even when file is unchanged | Stat-keyed (`[abs-path mtime-ms size-bytes]`) bounded in-memory cache | **Critical:** eliminates 3×/sec full EDN parses (~`840 ms/s`) with zero staleness |
| **Derived aggregate (`tool-rows`)** | Re-folds all usage events on every tick | Memoized alongside `[abs-path mtime-ms size-bytes]` | **High:** eliminates redundant O(N) folds when `usage.edn` is unchanged |
| **PID liveness check (`pid-alive`)** | Spawns external `kill -0 <pid>` subprocess (`10–30 ms` each) | In-process `java.lang.ProcessHandle/of` (`~0.01 ms`, zero forks) | **High:** eliminates OS fork storms across `status` and `goal-rows` |
| **Repo `checkout-identity`** | Spawns 2× `git rev-parse` subprocesses every second (`~50 ms`) | Stat-keyed by `[root .git/HEAD content & ref mtime]` (falls back to `git rev-parse` only on change or non-standard git layout) | **High:** eliminates 2×/sec git subprocess forks while staying 100% accurate on `git commit`/`checkout` |

### Benefits, Trade-Offs & Correctness Guarantees

| Optimization | Benefits | Trade-Offs & Correctness Guards |
|---|---|---|
| **Bounded `read-edn-cached` (`[abs-path mtime-ms size-bytes]`, max 32)** | Instant cache hit when file is unchanged; immediate invalidation on any write (size or mtime change); isolated automatically across rebound `config/home` paths in tests | What if two writes happen within the same filesystem mtime tick with the *exact* same byte length? Only affects sub-millisecond identical-length overwrites; for `usage.edn` (append-only) size strictly grows on every append, guaranteeing 100% invalidation. Missing/corrupt files are never cached. |
| **Derived `tool-rows` cache (keyed by `usage.edn` stat)** | Zero O(N) fold cost when `usage.edn` is unchanged | Strictly keyed by `[abs-path mtime-ms size-bytes]`; recomputes immediately on any change. |
| **`ProcessHandle/of` for `pid-alive`** | Zero subprocess forks, ~1000× faster, cross-platform JVM standard | Handles invalid/non-numeric/out-of-range PIDs safely via `try`/`catch` returning `false`. |
| **Stat-keyed `checkout-identity`** | Zero `git rev-parse` forks on steady state; still updates immediately on commit/checkout | Keyed on `[canon-root head-text ref-mtime packed-refs-mtime]`; if `.git` is missing or a worktree file, runs `git rev-parse` and caches on `.git` mtime. |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Speedup Utility | Risk | Decision |
|---|---|---|---|---|
| Stat-keyed `read-edn-cached` + `tool-rows` cache | Low (~35 LOC) | **Extreme (~20–50× faster `deck-snapshot`)** | **Zero** (stat-keyed, bounded 32 entries) | **Ship in `v1.77.0`** |
| `ProcessHandle/of` `pid-alive` | Trivial (~6 LOC) | **High (eliminates `kill -0` forks)** | **Zero** | **Ship in `v1.77.0`** |
| Stat-keyed `checkout-identity` | Low (~20 LOC) | **High (eliminates 2×/sec `git` forks)** | **Zero** | **Ship in `v1.77.0`** |

---

## 3. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v177_web_data_cache_and_processhandle_test.clj`):**
  1. `read-edn-cached` returns cached value on unchanged file, invalidates immediately when file content/size changes, isolates rebound `config/home`, and never caches missing/corrupt files.
  2. `tool-rows` reflects newly appended `usage.edn` events immediately (zero staleness).
  3. `pid-alive` accurately detects current JVM PID (`true`), dead/bogus PID (`false`), and non-numeric input (`false`) without shelling out.
  4. `checkout-identity` returns exact `{:root :git}` and updates immediately when a temp git repo makes a new commit.
- **Chaos probes (`bb-agent.chaos-probes-hardening`, 120 → 122 probes):**
  - `:web-data-edn-cache-invalidates-on-append-and-isolates-homes`
  - `:web-data-processhandle-liveness-and-checkout-identity-freshness`
- **Empirical before/after receipt:** Re-run the exact `web/deck-snapshot` benchmark and record before/after ms/op in `CHANGELOG.md`.
