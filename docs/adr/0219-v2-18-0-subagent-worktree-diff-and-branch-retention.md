# ADR 0219 — v2.18.0: Subagent Git Worktree Diff Capture, Branch Retention & Pruning

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness (ported from `stablyai/orca` parallel worktree compare-and-merge; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`src/bb_agent/subagent.clj` already supported `:worktree true` via `git worktree add --detach`, **but unconditionally deleted the worktree in `finally` without capturing its diff or branch**. Any code edits made by a worktree-isolated subagent evaporated on return, making worktree isolation useless for parallel implementation or side-by-side comparison.

## 2. Rich Hickey Gap Analysis

| Capability | `stablyai/orca` Worktrees | Theseus `v2.17.0` (`spawn_subagent`) | Theseus `v2.18.0` (Worktree Diff & Retention) |
|---|---|---|---|
| **Isolated `git worktree` per worker** | Yes | Yes (detached only) | Yes (detached default, or named branch `theseus/wt-<id>` with `:keep_worktree true`) |
| **Returns changed files + diff to coordinator** | IDE diff pane | No (silently discarded on cleanup) | Yes — `:worktree/changed-files`, `:worktree/diff-stat`, bounded `:worktree/diff` (`<= 8000` chars) |
| **Keep worktree for compare & merge** | Yes | No (deleted in `finally`) | Yes (`:keep_worktree true` returns `:worktree/path` + `:worktree/branch`) |
| **Orphan worktree cleanup** | Daemon | None | `subagent/prune-worktrees!` (`git worktree prune` + stale `theseus-wt-*` removal) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Always capture bounded diff on `:worktree true`; opt-in `:keep_worktree true` branch** | 1 | 5 | 100% backward-compatible default cleanup; coordinator immediately sees every subagent edit or can merge `theseus/wt-<id>` cleanly | Retained worktrees stay on disk until merged/removed; `prune-worktrees!` cleans stale ones safely |

## 4. False-Positive & Latency Risk Check

- **Bounded diff:** Caps `:worktree/diff` at `8000` chars so large generated files never flood parent context.
- **Zero overhead when `:worktree` is false:** Neither `git worktree` nor `git diff` runs unless `:worktree true`.

## 5. Recommendation

Update `src/bb_agent/subagent.clj` with `capture-worktree-diff`, branch-backed `:keep_worktree true`, and `prune-worktrees!`; document `:keep_worktree` on `spawn_subagent` in `src/bb_agent/tools.clj`; add unit tests in `test/bb_agent/subagent_test.clj` and deterministic chaos probe `:subagent-worktree-captures-diff-and-supports-keep-worktree-branch` (`253/253`).
