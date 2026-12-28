# ADR 0313 — Telegram Daemon Log Hygiene: Graceful Shutdown `RejectedExecutionException`, Warm `bb_eval` `slurp`/`spit` & Daemon `PATH` (`v2.111.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Inspection of `/Users/moe/theseus/state/telegram-poll.log` and live Telegram topic `2109` (`telegram--1004253270604-topic-2109.edn`) revealed three runtime noise/failure classes:

1. **Graceful shutdown `RejectedExecutionException` storms (`telegram-poll.log`):** Every `launchctl kickstart -k` restart tore down Clojure's `future` executor while in-flight turns were emitting status/flow updates, spamming `status emit failed: Task ... rejected from ThreadPoolExecutor [Shutting down]` and leaving `:worker-running? true` stuck on Flow Cards.
2. **Warm `bb_eval` missing `slurp`/`spit` (`topic-2109.edn`):** `warm_eval/fresh-ctx` initialized SCI without binding `clojure.core/slurp` and `clojure.core/spit`, causing `warm bb_eval error: Unable to resolve symbol: slurp`.
3. **Telegram daemon `PATH` missing `~/.blood/bin` (`topic-2109.edn`):** `com.theseus.telegram.plist` omitted `/Users/moe/.blood/bin` from `PATH`, causing `repl_eval` and `shell` calls invoking `blood` to fail with `Cannot run program "blood"`.

## Decision

1. Swallow `RejectedExecutionException` cleanly in `core/safe-emit`, `plan/emit-plan!`, and `telegram_flow/upsert!` (resetting `:worker-running? false`).
2. Bind `'clojure.core {'slurp slurp 'spit spit}` in `warm_eval/fresh-ctx`.
3. Prepend `/Users/moe/.blood/bin` to `PATH` in `~/Library/LaunchAgents/com.theseus.telegram.plist` and reload the launchd service on install.

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.telegram-flow-test` → `30` tests, `130` assertions, `0` failures, `0` errors.
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
