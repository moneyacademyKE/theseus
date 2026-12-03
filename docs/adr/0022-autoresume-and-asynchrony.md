# ADR 0022: Durable Pending-Turn Autoresume & End-to-End Asynchrony

- **Status:** Accepted
- **Date:** 2026-12-03
- **Benchmark:** OpenCrabs (`pending_requests` boot auto-resume + non-blocking channel lanes)

## Context

Live Telegram & Web Deck operation surfaced five coupled reliability and asynchrony gaps:
1. **No chat-turn crash recovery:** Goals had `goal_bridge/recover-interrupted!`, but chat turns had no in-flight journal; process restarts dropped queued web turns and left interrupted Telegram turns without tool-progress breadcrumbs.
2. **10-second outbox dead-lettering:** `outbox/drain!` ran every 2s with `max-attempts = 5` and no backoff, dead-lettering replies during brief Wi-Fi or Telegram blips.
3. **Broken `/stop` & cancel parity:** `core/turn-cancelled?` read `:turn/cancel?` while `web_turn.clj` passed `:turn/cancelled?`; Telegram never registered cancel atoms or bypassed the per-session FIFO lane for `/stop`.
4. **Synchronous poll-loop & turn-start blocking:** `:edited` updates ran `rerun-edited-reply!` synchronously on the `getUpdates` poll thread; `telegram_presence/send-signal!` had no HTTP timeout, `reaction!` blocked turn start synchronously, and `with-typing-heartbeat` had no failure backoff and waited 2s on teardown.

## Decision

1. **Durable Pending-Turn Journal (`src/bb_agent/pending_turns.clj`):**
   - Atomic, file-locked EDN store (`state/pending-turns.edn`), zero new dependencies.
   - Records turn start, appends bounded `:tool/done` breadcrumbs (cap 24), removes on clean completion/error handling, and recovers non-stale (<6h) entries on boot.
   - Crash-loop guard: `max-resumes = 2` via `bump-resume!`; exceeding the cap clears the entry and notifies honestly.
   - Generates a context-aware `continuation-prompt` so resumed turns inspect workspace/session state instead of blindly repeating side effects.
2. **Outbox Exponential Backoff (`src/bb_agent/outbox.clj`, `telegram_lifecycle.clj`):**
   - Optional `:outbox-backoff-ms` schedule (`[5000 15000 45000 135000 300000]`, ~8.3 min across 5 attempts) stamps `:next-attempt/at` and skips cooled-down intents without burning attempts.
   - Omitting `:outbox-backoff-ms` preserves deterministic zero-sleep unit tests.
3. **Cancel Parity & `/stop` Bypass (`core.clj`, `telegram_intake.clj`, `telegram_lifecycle.clj`, `web_turn.clj`):**
   - `core/turn-cancelled?` honors both `:turn/cancel?` and `:turn/cancelled?`.
   - Telegram wires `register-turn-cancel!` / `unregister-turn-cancel!` and bypasses `telegram-lanes` for `:stop` alongside `approval-reply?`.
4. **Non-Blocking Edits & Bounded Async Presence (`telegram_lifecycle.clj`, `telegram_presence.clj`, `telegram_intake.clj`):**
   - `:edited` updates dispatch asynchronously onto per-(chat, topic) `telegram-lanes`.
   - `send-signal!` enforces a 5s HTTP timeout; `reaction-async!` fires in a daemon future; `with-typing-heartbeat` backs off geometrically (`5s..30s`) on failure with 50ms teardown.
5. **Smart Web Deck Boot Recovery (`web_lane.clj`, `web_turn.clj`, `web.clj`):**
   - `web_turn/recover-lane! {:auto-resume? true}` (used on live boot in `web.clj`) auto-requeues never-started `:queued` jobs and auto-resumes checkpointed `:running` jobs with continuation prompts. Default 0-arg `recover-lane!` retains conservative `:interrupted` semantics for tests.

## Consequences

- **Positive:** Survives daemon restarts, launchd kickstarts, and brief network drops without losing prompts, repeating completed tools, freezing other chats, or dead-lettering replies.
- **Trade-offs:** One small atomic EDN write per completed tool (~microseconds on APFS); capped at 2 auto-resumes per turn to prevent poison crash loops.
- **Verification:** `clj-kondo` 0 errors / 0 warnings; `bb-agent.autoresume-async-test` + `e2e.outbox-test` + `bb-agent.telegram-flow-test` + `bb-agent.telegram-lifecycle-test` + `e2e.telegram-test` + `bb-agent.session-lane-test` + `e2e.telegram-presence-test` all green (43 tests, 180 assertions).

## Polish Wave (Same Day)

- **Boot duplicate-execution guard:** Persisted `:update-ids` on `pending-turns` entries; `telegram_lifecycle/poll-loop!` marks resumed `:update-ids` in `state/save-seen!` and `in-flight-updates` BEFORE starting `run-poll-cycles!` so `getUpdates` never replays the raw message behind `resume-pending-turn!`.
- **Outbox batch circuit-breaker:** When `:outbox-backoff-ms` is enabled, `outbox/drain!` short-circuits (`reduced`, `:circuit-broken? true`) on the first transient failure so a multi-message backlog during an outage doesn't multiply timeout latency on the poll thread.
- **Stale GC:** Added `pending-turns/prune-stale!` (invoked on boot by both Telegram and Web Deck).
- **Edited-message `/stop` parity & visible resume breadcrumbs:** Wired `register-turn-cancel!` / `:turn/cancel?` into `rerun-edited-reply!`, and seeded explicit `auto-resume` events on both Web Deck job streams and Telegram flow cards.
