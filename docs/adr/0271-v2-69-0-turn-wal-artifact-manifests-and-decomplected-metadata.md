# ADR 0271 — Antigravity Session Steals: Per-Round Turn WAL, Artifact Manifests, & De-Complected Metadata (`v2.69.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.69.0`

## Context

Comparing Google Antigravity's live conversation architecture against Theseus `v2.68.0` identified three high-leverage session primitives that fit cleanly into Theseus's pure-EDN, zero-dependency design:

1. **Mid-turn crash recovery & per-round KV-cache telemetry:** Antigravity appends every step to an append-only JSONL log with `cache_read_tokens`, whereas Theseus only persisted at `finish-turn`.
2. **Per-session artifact awareness across compaction:** Antigravity indexes created `.md` reports/plans into `<CONTEXT_SUMMARY>` so compaction never forgets deliverables or child branches.
3. **De-complected session metadata:** Antigravity separates user-editable `annotations` (`title`, `tags`, `pinned`, `archived`) and derived live `state` (`runState`: `IDLE | RUNNING | CANCELLING`) from runtime properties.

## Decision

Add `src/bb_agent/session_journal.clj` (170 LOC) and wire it into `core.clj`, `compression.clj`, `session_ops.clj`, and `telegram_intake.clj`:

- **Per-Round Turn WAL (`state/sessions/wal/<id>.ednl`):** `append-round-wal!` appends one compact EDN line per tool round (`:round`, `:tools`, `:statuses`, `:input-tokens`, `:cache-read-tokens`, `:output-tokens`), `clear-round-wal!` removes it on `finish-turn`, and `format-wal-recovery` injects an `[Interrupted Turn Recovery]` note if a prior turn crashed mid-flight.
- **Session Artifact Manifest (`state/session-artifacts/<id>.edn`):** `write_file` calls producing `.md` files auto-record into the session manifest (deduped, capped at 12), and `format-compaction-manifest` appends `[Session Manifest]` (artifacts + child forks) inside `compression/compress-session-turns!`.
- **De-Complected Metadata & Telegram Controls:** `annotate-session!` manages `:annotations` (`:title`, `:tags`, `:pinned?`, `:archived?`), `set-run-state!` tracks `:state {:run-state :idle|:running|:cancelling}`, `fork-session!` preserves `:root/session-id`, and `/session title|tag|pin` exposes annotation controls in Telegram.

## Consequences

- Mid-turn crashes leave an actionable round-by-round recovery note and per-round `cache_read_tokens` trail.
- Compaction summaries retain durable pointers to created `.md` deliverables and child forks.
- User annotations never race with runtime metadata updates, with zero new dependencies and all files `<500 LOC`.
