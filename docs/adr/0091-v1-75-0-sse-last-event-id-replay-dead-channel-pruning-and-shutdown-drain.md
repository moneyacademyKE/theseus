# ADR 0091 — Web Deck Gapless SSE (`id:` / `Last-Event-ID` Replay), Dead-Channel Pruning & Graceful `server_shutdown` Drain (`v1.75.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing (following Pillar A in `v1.73.0` and Pillar B in `v1.74.0`)
- **Benchmark Bar:** OpenCrabs + modern streaming coding-agent web harnesses (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

Inspecting `src/bb_agent/web.clj` and `web/js/api.js` under live Cloudflare Tunnel + hourly daemon restarts revealed four concrete SSE reliability gaps:

1. **No SSE `id:` or `Last-Event-ID` replay:** `sse-frame` emitted `event: state\ndata: ...\n\n` without a monotonic `id: <seq>`. When a mobile connection or reverse proxy drops an SSE stream and `EventSource` reconnects, the browser cannot send `Last-Event-ID` and the server cannot immediately replay missed state — leaving the UI waiting up to `sse-pulse-ms` (1s+) or missing intermediate transitions.
2. **No graceful `server_shutdown` drain:** `install-shutdown-hook!` drained `turn/jobs` on `SIGTERM` but never stopped `broadcaster` or notified connected SSE clients; `start-deck!`'s stop-fn closed SSE channels abruptly with no `server_shutdown` event, causing browsers to treat planned restarts as unexplained transport errors.
3. **Silent dead-channel retention:** `sse-write!` caught and ignored write exceptions (returning `nil`), so a half-closed socket whose `on-close` callback hadn't fired stayed in `@sse-clients` consuming a slot of `max-sse-clients` (`32`) until the next auth check or OS timeout.
4. **Swallowed broadcaster exceptions:** `broadcaster-loop!` caught `(catch Exception _ nil)` with zero telemetry in `@broadcaster`.

### Feature Comparison Table

| Capability | Theseus (`v1.74.0`) | Production Streaming Harnesses | Gap & Impact |
|---|---|---|---|
| **Monotonic `id:` + `Last-Event-ID` replay** | Absent | Bounded ring buffer + immediate replay on reconnect | High: instant state hydration across Cloudflare/Wi-Fi drops |
| **Client-side `seq` deduplication** | Absent | Drops `id <= lastEventId` frames | Medium: prevents duplicate state renders on replay |
| **Graceful `server_shutdown` SSE event** | Absent — abrupt socket close | Emits `event: server_shutdown` before close; client displays `restarting…` | High: clean UX during hourly daemon deploys |
| **Dead-channel eviction on write failure** | Absent — `sse-write!` swallows errors | Returns boolean; evicts failed channels immediately | High: prevents zombie sockets from exhausting `max-sse-clients` (32) |
| **Broadcaster error telemetry** | Swallowed silently | Tracks `:error-count` + `:last-error` in `@broadcaster` | Medium: observable health without crashing loop |

### Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **Bounded `sse-history` ring buffer (max 16)** | O(1) memory bound; instant reconnect catch-up via `Last-Event-ID` header or `?last_event_id=` | Replaying all 16 full snapshots on reconnect would waste bandwidth → replay only the **latest** entry whose `id > last-event-id` (since each `state` frame is a full snapshot), updating `:fp-sent` so the next pulse does not duplicate it. |
| **`close-all-sse-clients!` on shutdown** | Clients immediately know the server is restarting (`restarting…`) instead of silently stalling | Wired into both `start-deck!`'s stop-fn and `install-shutdown-hook!`; best-effort write before close so shutdown never blocks. |
| **Dead-channel eviction on `sse-write!` false** | Frees `max-sse-clients` slots immediately on broken pipe | Purely additive; existing `on-close` handler stays intact as defense-in-depth. |
| **Client `lastEventId` dedup in `web/js/api.js`** | Zero duplicate renders across reconnects | Only deduplicates positive integer `e.lastEventId`; resets cleanly on `stop()`. |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Reliability Utility | Regression / Latency Risk | Decision |
|---|---|---|---|---|
| Monotonic `id:` + bounded `sse-history` + `Last-Event-ID` replay | Low (~30 LOC) | **Very High** | **Zero** (only fires on reconnect with `Last-Event-ID`) | **Ship in `v1.75.0`** |
| `close-all-sse-clients!` (`server_shutdown` event) + client handler | Low (~20 LOC) | **High** | **Zero** | **Ship in `v1.75.0`** |
| Dead-channel eviction on `sse-write!` failure + broadcaster error counters | Low (~15 LOC) | **High** | **Zero** | **Ship in `v1.75.0`** |

---

## 2. Decision & Verification Plan

- **Unit tests (`test/bb_agent/v175_sse_replay_and_shutdown_drain_test.clj`):**
  1. `sse-frame` emits `id: <n>\nevent: ...\ndata: ...\n\n` when given an id, and `push-snapshot!` increments `sse-seq`, records bounded `sse-history` (capped at `sse-history-cap`), and broadcasts `id:` frames.
  2. `replay-entry-for` / `parse-last-event-id` returns the latest entry with `(:id entry) > last-id`, `nil` when client is already caught up (`last-id >= latest`), and handles header or query param safely.
  3. Failed `sse-write!` evicts the broken channel from `@sse-clients` immediately.
  4. `close-all-sse-clients!` broadcasts `event: server_shutdown` with `{"reason":"restarting"}` before closing and clearing `@sse-clients`.
- **Node web test (`test/web/deck.test.mjs`):**
  - Verify `web/js/api.js` wires `server_shutdown` listener (`restarting…`) and `lastEventId` deduplication.
- **Chaos probes (`bb-agent.chaos-probes-hardening`, 116 → 118 probes):**
  - `:web-sse-replays-missed-state-on-last-event-id-and-caps-history`
  - `:web-sse-shutdown-broadcasts-drain-and-evicts-dead-channels`
