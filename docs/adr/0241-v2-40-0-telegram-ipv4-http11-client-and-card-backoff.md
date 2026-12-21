# ADR 0241 — v2.40.0 Telegram IPv4/HTTP 1.1 Resettable Client & Shared Flow/Plan Card Backoff

- **Status:** Accepted
- **Date:** 2026-12-21
- **Release:** `v2.40.0`

## Context
Live `telegram-poll.log` exhibited repeated `java.net.http.HttpTimeoutException: request timed out` bursts across `getUpdates` (`telegram poll error #30`), Flow Card edits, Plan Card edits, and `sendVideo`. Empirical probing (`curl -4` 0.65s vs `curl -6` timeout) proved IPv6 to `api.telegram.org` is blackholed on the host network, while `babashka.http-client/default-client` kept reusing wedged HTTP/2/IPv6 connections with no reset and `upsert-plan-card!` ran synchronously on the turn thread with no backoff.

## Decision
1. Prefer IPv4 (`java.net.preferIPv4Stack=true`) at startup in `bb-agent.cli` and `bb-agent.telegram-delivery` before `HttpClient` initialization.
2. Introduce a dedicated resettable HTTP/1.1 `telegram-http-client` (`5s` connect timeout) in `bb-agent.telegram-delivery`, shared by `bb-agent.telegram-lifecycle/api-get`, that resets automatically on `HttpTimeoutException` or `IOException`.
3. Bound Flow/Plan Card edits to `:timeout-ms 8000`, share `:backoff-until` across `do-upsert!` and `upsert-plan-card!`, and run `upsert-plan-card!` asynchronously via `delight/run-parallel!` when `:async?` is true.

## Verification
- `bb lint`: 0 errors, 0 warnings · `bb test-roster`: 292/292 · `bb test:fast`: 12 tests, 103 assertions, 0 failures
- `bb-agent.telegram-flow-test` + `e2e.telegram-flow-test` + `e2e.telegram-test` + `e2e.telegram-commands-test`: 0 failures, 0 errors
- `bb certify`: **100/100 Grade A+**, Certified: YES (`277/277` chaos probes)
