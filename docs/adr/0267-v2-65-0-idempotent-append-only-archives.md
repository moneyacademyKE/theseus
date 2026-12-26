# ADR 0267: Idempotent O(delta) Append-Only Session & Usage Archives (`v2.65.0`)

- **Date:** 2026-12-26
- **Status:** Accepted & Verified (`v2.65.0`)

## Context

`boot-self-heal!` crashed on `v2.64.0` boot with `Required array length 2147483646 + 2 is too large`. Forensic inspection found `/Users/moe/theseus/state/sessions/archive/default.edn` had ballooned to **1.0 GB** because:
1. `session/slim-old-turn` did not mark turns `:session/compacted? true`, so every boot re-archived all 35 older turns of `default.edn` whenever the hot tail exceeded 2 MB.
2. Both `session/compact-session-file!` and its sibling `usage/compact-usage-file!` read the entire existing archive into RAM (`aio/read-edn-safe`) and rewrote it via `pr-str` (`O(N^2)`), eventually overflowing Java's 2 GB `StringBuilder` limit.

## Decision

1. **Idempotent Session Compaction (`src/bb_agent/session.clj`):** Stamp `:session/compacted? true` in `slim-old-turn` and filter `(remove :session/compacted? old-turns)` before archiving — repeated runs are instant no-ops with zero duplicate writes.
2. **O(delta) Append-Only Archives (`src/bb_agent/session.clj`, `src/bb_agent/usage.clj`):** Append only newly archived turns/events as newline-delimited EDN (`.edn.jsonl`, `0600`) without ever reading the existing archive into RAM.

## Consequences

- `boot-self-heal!` runs cleanly in milliseconds with zero OOM risk and zero duplicate archive growth.
- Reclaimed >1.07 GB of duplicate archive bloat on disk.
