# ADR 0110 — v1.94.0: Bounded Telegram Group History Context, HTTP/2 `RST_STREAM` Infra Retry & Durable Outbox Fallback for Failure Notices

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.94.0`
- **Pillar:** Live Production Bug & Friction Fix (Telegram Group Long-Horizon Sessions)
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context & Forensic Receipts

Live inspection of `/Users/moe/theseus/state/sessions/telegram--1004253270604-topic-161.edn` (the `gleamunison` Telegram group topic) and `/Users/moe/theseus/state/telegram-poll.log` uncovered three compounding live bugs:

1. **Quadratic Group-History Prompt Bloat (`src/bb_agent/telegram_group_context.clj`):**
   - `history-block` injected up to 30 uncapped group messages (including the bot's own 3,000–4,500-char replies) verbatim into `user/input` on every turn.
   - Across just 10 turns in `topic-161`, `user/input` grew monotonically: `116` → `4,633` → `9,680` → `18,130` → **`23,688` chars** — and every turn persisted that duplicated block in `session.edn`, re-sending it on subsequent turns (`O(N^2)` bloat). This inflated prompts until `infered-local` blew its 30s pre-commit TTFT budget (`504 Pre-commit budget exhausted after 2 attempts in 30003ms`).
2. **Unretryable HTTP/2 `RST_STREAM` (`src/bb_agent/error_classifier.clj`):**
   - When fallback advanced from `infered-local` (`504`) to `infered-router`, Java's `HttpClient` emitted `Received RST_STREAM: Protocol error` (`telegram-poll.log:12922`).
   - `error-classifier/classify` had `"goaway"` and `"connection reset"`, but lacked `"rst_stream"`, `"protocol error"`, and `"stream reset"` — filing it as `:kind :unknown` (non-retryable!) and aborting the turn with zero retries.
3. **Silent Dropped Failure Notices (`src/bb_agent/telegram_intake.clj`):**
   - On turn failure, `notify-turn-failure!` called `delivery/send-message!` directly without durable outbox fallback. When Telegram hit a transient `HttpTimeoutException: request timed out` (`telegram-poll.log:12924`), the error notice was logged and dropped — leaving the user in the group with complete silence.

## Rich Hickey Gap Analysis

### Feature Comparison Matrix

| Capability | OpenCrabs | Theseus `v1.93.0` | Theseus `v1.94.0` |
|---|---|---|---|
| Telegram group history envelope size | Bounded rolling window | Unbounded (grew to 23.7 KB/turn, `O(N^2)` in session) | **Bounded** (`320` chars/entry, `3,000` chars/block, newest-first kept) |
| HTTP/2 `RST_STREAM` / `Protocol error` classification | Retryable transport error | `:unknown` (fail-fast, 0 retries) | **`:infra` (retryable with backoff)** |
| Turn failure notice on transient Telegram timeout | Durable retry queue | Logged and dropped (`telegram failure notice failed`) | **Enqueued into durable `outbox`** on transient failure |

### Benefits & Tradeoffs

| Fix | Benefits | Tradeoffs |
|---|---|---|
| Per-entry (`320` chars) & total (`3,000` chars) caps in `telegram-group-context/history-block` | Eliminates `O(N^2)` prompt bloat in group topics (23.7 KB → ≤ 3 KB), slashing TTFT and preventing `504` timeouts; still preserves recent sender/reply context | Long assistant replies in the group-history prefix are truncated to their first 320 chars (full prior turns already live in session history!) |
| Add `"rst_stream"`, `"protocol error"`, `"stream reset"` to `:infra` in `error_classifier.clj` | Transient HTTP/2 stream resets automatically retry instead of aborting long-horizon turns | None — HTTP/2 `RST_STREAM` is a textbook transport-layer error, never an auth/billing/logic error |
| Enqueue failed `notify-turn-failure!` delivery into `outbox` | Users always receive the failure notice once Telegram recovers; zero silent dead turns | Minor: terminal Telegram errors (e.g., deleted thread) still fail without infinite loop via existing outbox terminal-error classification |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|---|
| Strip group history completely from `user/input` | Low | Medium (breaks multi-sender group awareness) | Reject |
| Cap `history-block` per-entry + total budget, classify `RST_STREAM` as `:infra`, outbox-fallback `notify-turn-failure!` | Very Low (~35 LOC across 3 files) | Very High (directly resolves all 3 verified live production failures) | **Adopt** |

## Decision

1. Add `default-max-entry-chars` (`320`) and `default-max-block-chars` (`3000`) to `bb-agent.telegram-group-context/history-block`, keeping the newest entries that fit (oldest-first order preserved).
2. Add `"rst_stream"`, `"protocol error"`, `"stream reset"`, and `"channel closed"` to `:infra` in `bb-agent.error-classifier`.
3. Update `notify-turn-failure!` in `bb-agent.telegram-intake` to enqueue into `bb-agent.outbox` when `delivery/send-message!` throws a transient error.
4. Cover all three fixes with Red/Green tests (`test/bb_agent/v194_telegram_group_resilience_and_rst_stream_test.clj`) and 2 deterministic chaos probes (`156` total).
