# ADR 0268: Path-Lock GraalVM Type Hints, Full `str`/`set` Workflow Aliases, & Code Mode `:repl-gate` Credit (`v2.66.0`)

- **Date:** 2026-12-26
- **Status:** Accepted & Verified (`v2.66.0`)

## Context

Live session logs from `telegram--1004253270604-topic-652` surfaced three friction points:
1. `path_lock.clj` emitted `Recovered failure: :bb-agent.path-lock/release-path-lock java.lang.NoSuchFieldException` on every lock release because `(.release lock)` reflected on package-private `sun.nio.ch.FileLockImpl` under GraalVM/JDK 25.
2. `workflow_helpers/static-str-ns` omitted `str/trimr`, `str/triml`, `str/capitalize`, `str/index-of`, etc., causing `Unable to resolve symbol: str/trimr` inside `run_workflow`.
3. Passing in-process verification workflows (`verify-changed!`, `run-ns-tests`) inside `run_workflow` did not credit the parent turn's `:repl/evals` atom for `:repl-gate`.

## Decision

1. Add `^FileLock` / `^FileChannel` / `^RandomAccessFile` type hints in `src/bb_agent/path_lock.clj` (zero reflection, zero `NoSuchFieldException`).
2. Complete `static-str-ns` and `static-set-ns` in `src/bb_agent/workflow_helpers.clj`.
3. Credit `(:repl/evals cfg)` in `src/bb_agent/tool.clj` when `run_workflow` returns `:ok` with passing verification/test results or `repl_eval`/`bb_eval` inner calls.

## Consequences

- Eliminates all `path-lock` reflection spam from `telegram-poll.log`, prevents `str/*` resolution errors in Code Mode scripts, and lets Code Mode verification workflows satisfy `:repl-gate` cleanly.
