# ADR 0255: Usage Ledger `(mtime, size)` Cache & Rolling Tool-Event Compaction (`v2.53.0`)

- **Status:** Accepted
- **Date:** 2026-12-25
- **Release:** `v2.53.0`

## Context

Empirical profiling of live `/Users/moe/theseus/state/usage.edn` revealed a **16 MB** file containing **79,300** events (`2,436` `:turn` events + `76,864` `:tool` events). Because `usage/tool-event!` called `usage/append-event!` under a global `usage-lock` on **every single tool call**, every tool execution paid `1,131ms` to parse + `~1,500ms` to rewrite 16 MB (~2.6s per tool call, serializing 8-wide parallel `run_workflow` batches), and `cost-guard/evaluate` paid `1,143.7ms` at every turn start.

## Decision

1. **In-memory `(mtime, size)` cache on `usage/load-events` (`src/bb_agent/usage.clj`):** Eliminates redundant disk reads/EDN parses when `usage.edn` is unchanged on disk, updated immediately on every `write-events!`.
2. **Rolling lossless `:tool` event compaction (`usage/compact-usage-file!`):** Keeps **100% of `:turn` events** + the newest `4,000` `:tool` events in hot `state/usage.edn`, archiving excess `:tool` events losslessly to `state/usage-archive.edn`. Auto-triggers in `append-event!` above `8,000` hot events and on every `self-heal/heal!`.
3. **Doctor `:usage-bloat` check (`src/bb_agent/doctor.clj`):** Warns whenever `usage.edn` exceeds `5 MB`.

## Measured Impact

- `usage.edn` size: **16.0 MB → 1.66 MB (9.6× smaller)**
- `usage/report`: **1,131.5ms → 11.65ms (97× faster)**
- `cost-guard/evaluate`: **1,143.7ms → 2.68ms (427× faster)**
- `bb doctor`: **16/16 [OK]** (`exit=0`)
- `bb certify`: **100/100 (Grade A+)** (`exit=0`)
