# ADR 0280 — Enable SSE Streaming in Headless CLI Mode (`v2.78.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.78.0`

## Context

CLI runs (`theseus --session ...`) consistently failed after exactly `~360s` (`3 × 120s`) on long file-generation rounds with `"All providers in fallback chain failed"`. Root cause: `core.clj` gated `:stream/on-delta` on `(and (:stream/enabled? active-cfg) (:status/emit active-cfg))`. Because headless CLI has no `:status/emit` callback, `provider.clj` (`stream? (and (fn? on-delta) (empty? images))`) fell back to non-streaming `http/post` with a hard 120s timeout instead of SSE streaming with `stream-request-timeout-ms`.

## Decision

1. Default `:stream/enabled? true` in `cli_agent/run-prompt!` when not explicitly configured.
2. Attach `:stream/on-delta` / `:stream/on-reasoning` in `core.clj` whenever `(:stream/enabled? active-cfg)` is true, falling back to a no-op `(fn [_] nil)` sink when `:status/emit` is nil.

## Consequences

- Headless CLI turns now use SSE streaming + `stream-request-timeout-ms` + `adaptive-stream-idle-timeout-ms`, matching Telegram parity and eliminating 120s hard-timeout clips on long generations.
