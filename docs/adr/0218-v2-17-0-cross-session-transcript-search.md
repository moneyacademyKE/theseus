# ADR 0218 — v2.17.0: Cross-Session Transcript Search (`session_search` Tool & `bb sessions`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 / Pillar 4 — RSI & Agent Effectiveness (ported from `stablyai/orca` `session-search`, ADR benchmark bar: OpenCrabs; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`/Users/moe/theseus/state/sessions/` holds `134+` rich EDN conversation transcripts (including a `121 MB` `default.edn` and `27 MB` Telegram topic logs), yet agents and operators had no fast way to search across past turns ("how did we fix X earlier?"). Naive `(edn/read-string (slurp f))` across 240+ MB of EDN would stall or OOM.

## 2. Rich Hickey Gap Analysis

| Capability | `stablyai/orca` (`session-search`) | OpenCrabs | Theseus `v2.16.0` | Theseus `v2.17.0` (`session_search`) |
|---|---|---|---|---|
| **Cross-session transcript search** | CLI + UI | SQLite FTS | None (manual grep on `.edn`) | Native `session_search` tool + `bb sessions search` CLI |
| **Recency-first ordering** | Yes | Yes | N/A | Sorted by file mtime descending |
| **Mega-file safety (121 MB `default.edn`)** | Indexed DB | SQLite | Would OOM/hang | Raw substring pre-filter + `max-file-bytes` streaming/skip + hard `1500 ms` deadline |
| **Secret redaction on excerpts** | Varies | Varies | N/A | Mandatory `session/redact-secrets` on every returned snippet (`<= 180` chars) |
| **Zero new deps** | No (Node/SQLite) | Rust crate | Yes | Yes (pure Babashka + `edamame`/`clojure.edn`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Recency-ordered pre-filtered EDN scan + hard deadline (`src/bb_agent/session_search.clj`)** | 1 | 5 | Zero background indexer, zero stale index drift, millisecond recall across 134+ sessions, secret-redacted excerpts | Skips mega-files `> 12 MB` (reporting `:skipped-large` count) unless explicitly targeted by `:session_prefix` |

## 4. False-Positive & Latency Risk Check

- **Latency ceiling:** Hard `deadline-ms` (default `1500 ms`) + raw case-insensitive substring pre-filter before `edn/read-string` ensures sub-second response even on large session directories.
- **Secret safety:** Every snippet passes through `session/redact-secrets` before returning to the LLM or CLI stdout.

## 5. Recommendation

Create `src/bb_agent/session_search.clj`, register `session_search` in `src/bb_agent/tools.clj` and `src/bb_agent/autonomy_wiring.clj`, add `bb sessions` CLI task in `bb.edn`, add `test/bb_agent/session_search_test.clj` (registered in `bb.edn`), and add deterministic chaos probe `:session-search-finds-redacted-excerpts-and-respects-prefix-and-corrupt-files` (`252/252`).
