# ADR 0115 — Eliminate All Remaining Sources of Lossiness (`v1.99.0`)

- **Status:** Accepted
- **Date:** 2026-12-08
- **Pillar:** B — Core Coding-Agent Effectiveness & Friction Removal
- **Supersedes / Extends:** [ADR 0114](0114-v1-98-0-lossless-truncation-offload-across-all-8-sites.md)

## Context

In `v1.98.0` (ADR 0114), we introduced `aci/bounded-with-offload!` and wired the first 8 lossy tool/extractor truncation sites (`repl`, `browser_tool`, `a2a_tool`, `mcp_client`, `workflow`, `tool/process` timeout writers, `telegram_extract`, `telegram_voice`, `read_session_turns`).

A full codebase audit across all `src/bb_agent/**/*.clj` files for remaining `(subs ...)`, `(take ...)`, compaction fallbacks, persistence caps, RTK line drops, and delivery slices surfaced **10 additional real sources of data loss** across 8 namespaces where payloads were still silently truncated or discarded without leaving a recoverable disk pointer.

## Rich Hickey Gap Analysis

Benchmark bar: **OpenCrabs** (plus Claude Code and Codex for industry reference; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20).

### Feature Comparison Matrix

| Lossy Seam | OpenCrabs | Claude Code / Codex | Theseus (`v1.98.0`) | Theseus (`v1.99.0`) |
|---|---|---|---|---|
| `git_diff` / `git_log` > `max_chars` | Externalized / FTS5-searchable | Re-run with narrower flags (inline lost) | Sliced `(subs raw 0 cap)` — tail lost | Spills full output via `aci/bounded-with-offload!` + `:offload/path` |
| `rtk` shell/git_status compaction | N/A (stores raw in 3-tier memory) | Hooks / proxy spill | Drops lines via `:drop-lines`/`:max-lines`, raw lost | Spills raw `:stdout`/`:stderr` before compacting + `:rtk/offload-path` |
| `compression` emergency overflow & ancient foldover | 3-tier memory preserves raw | Lossy prose summarization | Head+tail slice / `(subs combined)` — middle/tail lost | Spills full raw content + embeds `saved: <path>` pointer |
| `compression` pruned `:tool/requests` args | Stored in local DB | Dropped on compaction | Sliced to 200 chars — rest lost | Spills full arg + embeds `full saved: <path>` |
| `session.edn` persistence caps (`:tool/results` 32KB, `:tool/requests` 4KB) | Full SQLite/FTS5 archive | JSONL append-only | Sliced at persistence — tail lost | Spills full value (skipping already-offloaded) + inline pointer |
| `time_travel` cumulative diff > 8KB | Shadow repo diff | N/A | Sliced `(subs raw 0 8000)` — tail lost | Spills full diff via `aci/bounded-with-offload!` + `:offload/path` |
| `acp_helpers` embedded `file://` > 32KB | Path reference | Path reference | Sliced `\n[truncated]` (no hint) | Points directly to live file `<p>` for `read_file` (zero extra disk I/O) |
| `schedule` command-lane Telegram delivery > 4KB | Chunked / artifact link | N/A | Hard `(subs final 0 4000)` — tail dropped | Spills full output (`:strict-cap? true`) + inline pointer within 4000 chars |
| `telegram_notes` edited messages > 2KB | Full DB log | N/A | Sliced `[truncated]` — tail lost | Spills full edited message (`:strict-cap? true`) + inline pointer |
| `web_extras` `/api/diff` > 48KB | Full diff viewer | Full diff | Sliced `\n… [truncated]` | Spills full diff + returns `:offload/path` on JSON response |

### Benefits vs. Tradeoffs

| Dimension | Benefit | Tradeoff / Mitigation |
|---|---|---|
| **Zero silent data loss** | Every bounded tool, compactor, persister, and delivery seam preserves 100% of raw bytes on disk (`0600`). | Extra files under `<home>/state/tool-outputs/`; already bounded by `self-heal` 24h TTL GC. |
| **Zero hot-path latency** | `aci/bounded-with-offload!` does zero disk I/O when `(<= (count s) cap)`. | Disk write only occurs on genuinely oversized payloads (> 2KB–48KB). |
| **Dedup on persistence** | `session/cap-tool-results` skips re-spilling strings that already carry `(inspect with read_file)`. | Avoids double-offloading outputs already spilled by `aci` or tools. |
| **Zero new dependencies** | Reuses leaf namespace `bb-agent.aci` (`atomic-io`, `babashka.fs`). | Zero circular deps, zero `bb.edn` changes. |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Verdict |
|---|---|---|---|
| `git_diff` + `git_log` offload (`tool/process.clj`) | Low | Very High | **Ship** |
| `rtk` raw spill before compaction (`rtk.clj`) | Low | High | **Ship** |
| `compression` overflow / pruned-arg / ancient-tier spill (`compression.clj`) | Medium | Very High | **Ship** |
| `session` persistence cap offload (`session.clj`) | Low | Very High | **Ship** |
| `time_travel` cumulative diff offload (`time_travel.clj`) | Low | Medium | **Ship** |
| `acp_helpers` `read_file` pointer (`acp_helpers.clj`) | Trivial | High | **Ship** |
| `schedule` command-lane delivery offload (`schedule.clj`) | Low | High | **Ship** |
| `telegram_notes` + `web_extras` offload | Low | Medium | **Ship** |

## Decision

Wire all 10 remaining lossy sites onto `aci/bounded-with-offload!` / `aci/offload-output!` (and a zero-I/O live-file `read_file` pointer for `acp_helpers/read-file-uri`), keeping every existing marker, `:strict-cap?` bound, and zero-I/O fast path intact.

## Verification Plan

1. Red/Green TDD in `test/bb_agent/v199_zero_lossiness_test.clj` covering all 10 sites with isolated temp `config/home`.
2. Register in `bb.edn` (`test-roster` 264/264).
3. Add 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`164` → `166` probes).
4. Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:bb-agent`, `bb test:fast`, `e2e.*`, `bb certify` 100/100 Grade A+).
