# ADR 0062 — Outbox Terminal Fast-DLQ, Self-Heal Log Rotation, Clean Auto-Resume & Async Flow Test Isolation (`v1.46.0`)

- **Status:** Accepted
- **Date:** 2026-12-04
- **Release:** `v1.46.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`).

---

## 1. Context & Empirical Live Findings

Auditing live `/Users/moe/theseus/state/` and daemon logs immediately uncovered **four operational friction bugs**:

1. **Outbox Retrying Terminal Telegram Errors 5× & Circuit-Breaking Healthy Chats (`src/bb_agent/outbox.clj`):**
   - `telegram-poll.log` showed 5 full backoff attempts (~8.3 minutes each) for `:terminal` Telegram errors (HTTP 400/403 invalid/unreachable `chat_id`), AND because `:outbox-backoff-ms` returns `(reduced ...)` on any exception, one bad `chat_id` circuit-broke the entire drain tick for all healthy chats.
2. **Unbounded `schedule-tick.log` Growth (35.5 MB on disk):**
   - `state/schedule-tick.log` grew to `35,478,762` bytes of `daemon-cycles=1 daemon-ran=0` lines with no automatic rotation in `bb-agent.self-heal`.
3. **Double-Wrapped `[Telegram group "unknown" — from unknown, ID ]` on Auto-Resume (`src/bb_agent/telegram_intake.clj`):**
   - `resume-pending-turn!` passed a synthetic message through `group/agent-input`, prepending `[Telegram group "unknown" — from unknown, ID ]` ahead of `[Auto-resume after daemon restart ...]`, polluting resumed prompts.
4. **Async Flow Test Leaking Fake `chat_id 123` into Live Outbox (`test/bb_agent/telegram_flow_test.clj`):**
   - `async-flow-never-blocks-turn-on-slow-telegram` returned before its background future ran `delivery/send-message!`, causing the unstubbed call outside `with-redefs` to enqueue `{:chat_id 123, :text "...f0.clj..."}` into live `/Users/moe/theseus/state/outbox/`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | Theseus `v1.45.0` | Theseus `v1.46.0` |
|---|---|---|---|
| Outbox terminal-error handling | Non-retryable errors skip backoff | Retries 5× over 8.3m + circuit-breaks batch | **Immediate dead-letter on attempt 1; never blocks healthy chats** |
| Runtime `.log` size ceiling | Bounded log rotation | Unbounded (`schedule-tick.log` hit 35.5 MB) | **`self-heal` diagnoses `:oversized-logs` (>2 MB) and trims to tail 256 KB on `--apply`** |
| Auto-resume prompt fidelity | Preserves original metadata | Prepends fake `[Telegram group "unknown" ...]` | **`:theseus/auto-resume? true` skips `group/agent-input` re-wrapping** |
| Async test isolation | Isolated temp state | `telegram_flow_test` leaked `chat_id 123` to live outbox | **Awaits/isolates async worker inside `with-redefs`** |

### 2.2 Benefits, Tradeoffs & Complexity vs. Utility

| Change | Complexity | Runtime Overhead | Operational Utility | Verdict |
|---|---|---|---|---|
| `outbox/terminal-error?` fast-DLQ without circuit-break | Very Low (~15 LOC) | 0ms | **Very High** (eliminates head-of-line blocking + API spam) | **Ship now** |
| `self-heal` bounded log tail-trimming (>2 MB → 256 KB) | Low (~25 LOC) | <5ms on boot/heal | **High** (prevents unbounded disk bloat) | **Ship now** |
| Skip `group/agent-input` when `:theseus/auto-resume? true` | Trivial (~4 LOC) | 0ms | **High** (clean resumed prompts) | **Ship now** |
| Isolate `telegram_flow_test` async worker | Trivial (~6 LOC) | 0ms | **High** (zero live outbox pollution from tests) | **Ship now** |

---

## 3. Decision & Implementation Plan

1. **`src/bb_agent/outbox.clj`:** Add `terminal-error?` predicate; in `drain!`, dead-letter terminal errors immediately on attempt 1 without triggering `(reduced ...)` circuit-break on the batch.
2. **`src/bb_agent/self_heal.clj`:** Add `default-max-log-bytes` (`2 MB`), `default-keep-log-bytes` (`256 KB`), `:oversized-logs` in `diagnose`, and newline-aligned tail trimming (`:trimmed-logs`) in `heal! {:apply? true}`.
3. **`src/bb_agent/telegram_intake.clj`:** Tag `synthetic-msg` in `resume-pending-turn!` with `:theseus/auto-resume? true` and preserve `(:text input-message)` directly in `run-telegram-turn!`.
4. **`test/bb_agent/telegram_flow_test.clj`:** Settle the async flow inside `with-redefs` so background threads never touch live `outbox/`.
5. **Red/Green TDD + Chaos:** Add `test/bb_agent/v146_friction_fixes_test.clj` and 2 chaos probes (`:outbox-terminal-error-fast-dlq-no-head-of-line-block`, `:self-heal-trims-oversized-logs` → **61 probes** total).
