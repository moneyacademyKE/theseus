# ADR 0274 — Large-Repo Turn-0 Intelligence: CodeGraph Impact, 5-Hop Transitive Dep BFS, Exhaustive Marker Scans, & Pre-Prompt Placement (`v2.72.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.72.0`

## Context

On a realistic 180-file monorepo benchmark (`scripts/hillclimb_mega.clj` — 156 decoy modules across 12 packages + 5-hop dependency chains, 8-file signature refactor, 2-module new subsystem + 3-service wiring, 6-package `SEC-TODO`/`PERF-TODO` sweep, and transitive impact audit), `v2.71.0` still took **33 tool calls** (`mean = 6.60`, `5` errors, `100.7s`) because:

1. Small-repo prefetch (`<= 12` files) correctly skipped 180-file repos, leaving the model to run manual `search`/`read_file`/shell scripts (`M5-impact-audit` alone burned 14 calls & 100.6s).
2. `init-pf-block` was appended *after* the user prompt in `core.clj`, reducing model adherence on read-only audits.
3. Models burned 2–11 `shell` retries formulating `bb` `clojure.test` invocations instead of passing them directly to `edit_file :verify_cmd`.

## Decision

1. **Surgical Large-Repo Turn-0 Prefetch (`src/bb_agent/prefetch.clj`):**
   - Run `bb-agent.code-graph/query {:graph_op "impact"}` on qualified symbols (`ns/var`) mentioned in the prompt, injecting both the transitive caller graph and matching files.
   - Run a 5-hop `:require` BFS from explicitly named `.clj` files to pull deep dependency chains without touching decoy files.
   - Run an exhaustive single-pass scan over `src/` for uppercase markers (`SEC-TODO`, `PERF-TODO`, `FIXME`, `TODO`) mentioned in the prompt, clearly flagging when the match set is exhaustive.
   - Include a 1-line `bb.edn` `clojure.test` idiom ready to paste directly into `edit_file :verify_cmd`.
2. **Pre-Prompt System Context Placement (`src/bb_agent/core.clj`):** Place `init-cm-block`, `init-pf-block`, and turn directives *before* the final `{:role :user}` message so all providers attend to them first.

## Consequences

- On the 180-file Mega Benchmark (`opencrabs/combo`), tool calls dropped **33 → 5** (**6.6× reduction**, `mean 6.60 → 1.00`), errors dropped **5 → 0**, pass rate stayed **5/5 (100%)**, and total wall-clock dropped **100.7s → 19.3s (5.22× faster)** (`M1=1`, `M2=2`, `M3=1`, `M4=1`, `M5=0`).
- Zero new dependencies; `prefetch.clj` stays at `276 LOC < 500`.
