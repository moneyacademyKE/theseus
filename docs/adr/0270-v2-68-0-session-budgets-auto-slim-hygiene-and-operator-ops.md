# ADR 0270 — Deep Session Hardening: Per-Turn Budgets, Incremental Auto-Slim, Hygiene, Fork/Rewind, & Archive Search (`v2.68.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.68.0`

## Context

Empirical forensics on live Theseus session storage (`/Users/moe/theseus/state/`) compared against OpenCrabs's SQLite session architecture exposed five structural defects:

1. **Per-field cap ≠ per-turn cap:** `session/cap-tool-results` capped individual fields at `32 KB` without bounding the whole turn, allowing heavy 150–252 tool turns (`topic-757.edn`) to persist `1.96 MB` in one turn (`4.54 MB` for 6 turns; `120 ms` cold parse).
2. **Compaction watermark drift:** `session_search/compact-sessions!` truncated oversized files to 40 turns without invalidating `state/session-compaction/<id>.edn`, leaving dead checkpoints (`default.edn` watermark `1591` vs 40 actual turns; `topic-8.edn` `54` vs 40).
3. **Unbounded slimmed text:** `session/slim-old-turn` stripped `:tool/requests` and `:tool/results` but left `:user/input` and `:assistant/final` uncapped (`default.edn` remained `3.62 MB` across 35 already-compacted turns).
4. **Boot-only compaction & TTL-only `tool-outputs` GC:** active sessions accumulated 29+ uncompacted turns between restarts, and 3 runaway shell dumps (`165 MB + 55 MB + 38 MB`) consumed `259 MB` inside the 7-day TTL alongside `46.5 MB` of top-level `.archived`/`.corrupt` litter and `51` orphan metadata files.
5. **Missing operator ergonomics:** no first-class `fork`/`rewind`, no per-session runtime overrides, no compact `:turn/provenance` surviving slimming, and `session_search` could not see turns moved into `archive/*.edn.jsonl`.

## Decision

Keep Theseus's simple, inspectable EDN session format (skipping a complected SQLite rewrite) and ship two cohesive waves:

- **New high-cohesion module `src/bb_agent/session_ops.clj`:**
  - `cap-turn-results-budget` (`128 KB` per-turn `:tool/results` cap with lossless `aci/offload-output!` pointers).
  - `extract-turn-provenance` (`:turn/outcome`, `:turn/files-read`, `:turn/files-edited` surviving `slim-old-turn`).
  - `apply-session-overrides`, `set-session-override!`, `clear-session-overrides!` for per-session `:provider`, `:model`, `:tools/mode`, `:reasoning-effort` (honored in `core/run-turn!`).
  - `fork-session!`, `rewind-session!` (with snapshot + automatic checkpoint invalidation), and `session-summary` / `format-session-summary`.
  - `prune-tool-outputs-lru!` (`100 MB` total dir cap) and `heal-session-hygiene!` (moves legacy `.archived`/`.corrupt`/`.bak` litter into `archive/`, deletes drifted checkpoints, prunes orphan metadata).
- **`src/bb_agent/session.clj`:** per-turn `128 KB` budget, `16 KB` cap on `:user/input`/`:assistant/final` in `slim-old-turn`, `:turn/provenance` stamping, and incremental auto-slim in `append-turn!` once uncompacted turns reach `10` (keeping newest `5` hot).
- **`src/bb_agent/aci.clj`:** `5 MB` per-file head+tail cap (`max-offload-bytes`) in `offload-output!`.
- **`src/bb_agent/compression.clj` & `src/bb_agent/session_search.clj`:** auto-delete drifted compaction checkpoints on load and on truncation; add archive-aware `.edn.jsonl` fall-through search to `search-sessions`.
- **`src/bb_agent/self_heal.clj`:** lower `compact-bloated-sessions!` threshold to `512 KB` and wire `prune-tool-outputs-lru!` + `heal-session-hygiene!` into `heal!`.
- **`src/bb_agent/telegram_intake.clj`:** add `/session`, `/compact`, `/rewind [n]`, and `/fork <name>` native commands.

## Consequences

- Hot session `.edn` files stay small and fast across multi-day daemon uptimes without changing storage backends or adding dependencies.
- `state/tool-outputs/` and `state/sessions/` stay bounded by both per-file and total LRU caps.
- Operators gain non-destructive branching (`/fork`), recovery (`/rewind`), on-demand compaction (`/compact`), and live session diagnostics (`/session`) directly in Telegram.
