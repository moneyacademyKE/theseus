# ADR 0078 — Shadow-Git Checkpoint Build/Artifact Excludes & Self-Heal TTL Garbage Collection for Checkpoints, Timelines & Recipe Runs (`v1.62.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.62.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent storage-hygiene disclosures (Cline / Roo Code 40 GB shadow-git checkpoint bloat, Claude Code worktree/checkpoint retention)

## Context

2026 coding-agent postmortems highlight silent workstation disk exhaustion caused by per-turn shadow-git checkpoints and unbounded state directories. Direct inspection of `src/bb_agent/checkpoints.clj` and `src/bb_agent/self_heal.clj` surfaced two concrete gaps in Theseus:

1. **Incomplete Shadow-Git Excludes (`src/bb_agent/checkpoints.clj`):**
   `excludes-content` excluded `.git/`, `node_modules/`, `.env*`, `*.sqlite*`, `*.db`, `target/`, and `dist/`, but missed `.venv/`, `venv/`, `__pycache__/`, `build/`, `.next/`, `.nuxt/`, `.clj-kondo/`, `.cpcache/`, `.lsp/`, `.cache/`, `.gradle/`, `.terraform/`, `coverage/`, `*.log`, `*.tar.gz`, `*.zip`, `*.jar`, and `*.wasm`. Because `autonomy_wiring/maybe-auto-checkpoint!` snapshots workspaces with `git add -A` and `-c gc.auto=0`, build artifacts (including 76 MB `build/theseus-*` binaries) and Python virtualenvs could be committed into `<home>/state/checkpoints/<hash>/.git` and never freed.

2. **Missing TTL Garbage Collection in `self_heal.clj` (`src/bb_agent/self_heal.clj`):**
   `self-heal/heal!` already TTL-pruned `state/tool-outputs/*.txt` (7d), outbox dead-letters, eval trajectories, and oversized `*.log` files — but had **zero** retention GC for:
   - `<home>/state/checkpoints/<hash>/` shadow-git repos (14-day TTL),
   - `<home>/state/recipe-runs/*.edn` execution receipts (14-day TTL),
   - `<home>/state/timelines/*.edn` session checkpoint timelines (30-day TTL).

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Cline / Roo Code / Claude Code (2026) | Theseus `v1.61.0` | Theseus `v1.62.0` (Target) |
|---|---|---|---|---|
| Shadow-git checkpoint excludes (`.venv`, `build`, `.cpcache`, archives) | N/A | Often omits build/venv → 40 GB+ bloat | Only `node_modules`, `target`, `dist`, `.env`, `*.sqlite`/`*.db` | Full build/venv/cache/archive exclude list |
| Shadow-git repo TTL GC (`state/checkpoints/*`) | N/A | Manual cleanup / external script | None (grows unbounded with `gc.auto=0`) | `checkpoints/prune-stale-repos!` wired into `self-heal` (14d TTL) |
| Recipe-run & timeline TTL GC (`state/recipe-runs`, `state/timelines`) | Bounded logs | Manual task deletion | None | Wired into `self-heal/diagnose` + `self-heal/heal!` (14d / 30d TTL) |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Expand `checkpoints/excludes-content` + add `checkpoints/prune-stale-repos!` | Low (~30 LOC) | High — prevents multi-GB shadow-git bloat automatically | Only prunes repos whose latest activity exceeds 14 days (dry-run default) | **Ship** |
| Wire `:stale-checkpoints`, `:stale-recipe-runs`, `:stale-timelines` into `self-heal/diagnose` & `heal!` | Low (~25 LOC) | High — `boot-self-heal!` & `bb heal --apply` keep all durable state dirs bounded | Preserves active/recent timelines & checkpoints cleanly | **Ship** |
| Run `git gc --aggressive` on every turn | High (CPU/IO spikes) | Low | Slows turns; TTL pruning of stale shadow repos is O(1) and non-blocking | **Defer** |

## Decision

1. Expand `bb-agent.checkpoints/excludes-content` with `.venv/`, `venv/`, `__pycache__/`, `build/`, `.next/`, `.nuxt/`, `.clj-kondo/`, `.cpcache/`, `.lsp/`, `.cache/`, `.gradle/`, `.terraform/`, `coverage/`, `*.log`, `*.tar.gz`, `*.zip`, `*.jar`, `*.wasm` and refresh `.git/info/exclude` in `ensure-shadow-repo!` if outdated.
2. Add `bb-agent.checkpoints/prune-stale-repos!` (`{:apply? false :ttl-ms default-checkpoint-ttl-ms :now-ms ...}`) using `.git/index` / `.git/HEAD` / repo dir mtime to identify and optionally delete stale shadow-git repo directories.
3. Wire `checkpoints/prune-stale-repos!`, `stale-recipe-runs` (14d TTL), and `stale-timelines` (30d TTL) into `bb-agent.self-heal/diagnose` and `bb-agent.self-heal/heal!` (automatically running on every daemon boot via `autonomy_wiring/boot-self-heal!`).
4. Add Red/Green TDD tests in `test/bb_agent/v162_checkpoint_excludes_and_self_heal_gc_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **92 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Every durable state directory under `<home>/state/` (`tool-outputs`, `outbox/dead`, `evals`, `*.log`, `checkpoints`, `recipe-runs`, `timelines`) now has deterministic, dry-run-first TTL garbage collection.
- Zero overlap with parallel-session WIP files.
