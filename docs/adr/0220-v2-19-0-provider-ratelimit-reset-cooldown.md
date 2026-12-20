# ADR 0220 — v2.19.0: Provider Rate-Limit Reset-Window Tracking & Cooldown-Aware Fallback Routing

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness (ported from `stablyai/orca` rate-limit reset-window awareness; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

When an LLM provider returns HTTP `429` with `Retry-After` or `x-ratelimit-reset-requests` / `x-ratelimit-reset-tokens` headers:

1. `provider/parse-retry-after-ms` ignored OpenAI/Anthropic `x-ratelimit-reset*` duration headers (`"1m30s"`, `"250ms"`, `"12.5s"`, Unix epoch).
2. `fallback/try-chain` had no memory of a provider's active reset window — so every subsequent turn kept hammering the cooling primary first, paying a guaranteed 429 round-trip before failing over.

## 2. Rich Hickey Gap Analysis

| Capability | `stablyai/orca` (`rate-limits`) | Theseus `v2.18.0` | Theseus `v2.19.0` (Reset-Window Cooldown Routing) |
|---|---|---|---|
| **Parses `Retry-After` (sec / ms / HTTP-date)** | Yes | Yes | Yes |
| **Parses `x-ratelimit-reset*` (`1m30s`, `250ms`, epoch)** | Yes | No | Yes (`parse-duration-ms` + header fallback) |
| **Remembers active cooldown across turns** | Yes | No (hammers primary every turn) | Yes (`fallback/rate-limit-cooldowns` keyed by `[provider model]`) |
| **Pre-emptive cooldown-aware chain ordering** | Yes | No | Yes (`reorder-avoiding-cooldowns` moves cooling steps to tail; tries soonest-reset if all cooling) |
| **Zero new deps** | No | Yes | Yes (pure Babashka) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Move cooling steps to tail in `fallback/try-chain` (never drop)** | 1 | 5 | Eliminates wasted 429 primary round-trips during active reset windows; automatically returns to primary the instant `now >= reset-at-ms` | Bounded to `1s..300s` max cooldown so a bogus huge header can never permanently sideline a primary |

## 4. False-Positive & Latency Risk Check

- **Never strands a turn:** Cooling steps are demoted to the tail (sorted by earliest `reset-at-ms`), never removed — if all fallbacks fail or are cooling, the soonest-reset provider is still attempted.
- **Zero overhead on healthy turns:** Single atom map lookup (`< 1 µs`) per `try-chain` call.

## 5. Recommendation

Extend `parse-retry-after-ms` in `src/bb_agent/provider.clj` for `x-ratelimit-reset*` headers, add cooldown tracking (`record-rate-limit!`, `reorder-avoiding-cooldowns`, `cooldown-status`, `clear-cooldowns!`) wired into `fallback/try-chain` in `src/bb_agent/fallback.clj`, add unit tests in `test/bb_agent/fallback_test.clj`, and add deterministic chaos probe `:fallback-tracks-ratelimit-reset-cooldown-and-demotes-cooling-primary` (`254/254`).
