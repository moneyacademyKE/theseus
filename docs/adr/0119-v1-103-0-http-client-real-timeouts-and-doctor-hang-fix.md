# ADR 0119 — Real `babashka.http-client` Timeouts & Live `doctor` Stall Fix (`v1.103.0`)

- **Status:** Accepted
- **Date:** 2026-12-08
- **Pillar:** C — Robustness, Reliability & Runtime Self-Healing (Live Bug Fix First)

## Context

During live deployment verification of `v1.102.0`, `doctor/run-checks` hung indefinitely (>16s with zero output) against a stalled local provider socket. Full-file inspection of `src/bb_agent/doctor.clj` revealed a subtle `babashka.http-client` API mismatch:

- `doctor.clj:138` passed `:connect-timeout 1500 :request-timeout 3000` to `http/get`.
- `babashka.http-client` **silently ignores** both `:request-timeout` (the real key is `:timeout`) and `:connect-timeout` on per-request maps (connect timeout must be configured on `:client (http/client {:connect-timeout ms})`).
- A codebase-wide scan found the same ignored `:connect-timeout` pattern in `model_commands.clj:41` and all 3 `http/post` call sites in `provider.clj:407, 469, 713`, plus 2 completely unbounded `http/get` calls (zero `:timeout`) in `brief.clj:201, 278`.

## Rich Hickey Gap Analysis

| Site | Before (`v1.102.0`) | After (`v1.103.0`) | Impact |
|---|---|---|---|
| `doctor.clj` `:provider-reachable` | `:connect-timeout 1500 :request-timeout 3000` (both ignored → **infinite hang**) | Cached `:client (http/client {:connect-timeout 1500})` + `:timeout 3000` | Fixes live boot & `bb doctor` hang |
| `provider.clj` (3 POST sites) | `:connect-timeout` on request map (ignored) + `:timeout` | Memoized `connect-client [ms]` (`HttpClient`) + `:timeout` | Real TCP connect timeout without leaking `HttpClient` pools |
| `model_commands.clj` `/models` | `:connect-timeout` on request map (ignored) + `:timeout 3000` | Cached `:client (http/client {:connect-timeout 1500})` + `:timeout 3000` | Real connect + request bound |
| `brief.clj` (`fetch-quote`, `fetch-headlines`) | `{:throw false}` (**zero timeout**) | Cached `:client (http/client {:connect-timeout 5000})` + `:timeout 15000` | Prevents hourly brief cron hangs |

## Verification Plan

1. Red/Green TDD in `test/bb_agent/v1103_http_timeout_hardening_test.clj` using a real local stalling TCP `ServerSocket` (`accept` + sleep) verifying `doctor/run-checks` returns `:warning` in `< 4500 ms` instead of hanging, plus `provider/connect-client` memoization & connect-timeout verification.
2. Register in `bb.edn` (`test-roster` 268/268) and add 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`172` → `174` probes).
3. Full bare verification sweep + `bb certify` (`100/100` Grade `A+`) + live atomic deploy.
