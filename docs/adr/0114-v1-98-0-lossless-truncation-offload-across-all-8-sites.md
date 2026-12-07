# ADR 0114 — v1.98.0: Lossless Spill-to-Disk Truncation (`aci/bounded-with-offload!`) Across All 8 Lossy Sites

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.98.0`
- **Pillar:** Core Coding-Agent Effectiveness & Lossless Tool Ergonomics (user-requested full truncation elimination sweep)
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context

A full empirical audit of `src/bb_agent/**/*.clj` (`24` truncation sites) found `9` sites already lossless/paginated, `7` intentional protocol/UI/storage caps, and **`8` genuinely lossy sites** that appended `[truncated]` and silently discarded all bytes beyond their char ceiling with no file handle or recovery cursor:

1. `repl.clj` (`repl_eval`, `16 KB`)
2. `browser_tool.clj` (`browser_read`, `20 KB`)
3. `a2a_tool.clj` (`a2a_task`, `20 KB`)
4. `mcp_client.clj` (`mcp` tool calls, `50 KB`)
5. `workflow.clj` (`run_workflow` step output, `16 KB`)
6. `tool/process.clj` (`bounded-writer-str` on timed-out shell partial output, `16 KB`)
7. `telegram_extract.clj` (`20 KB`) & `telegram_voice.clj` (`8 KB`)
8. `tool/file.clj` (`read_session_turns`, `20 KB`)

## Rich Hickey Gap Analysis

### Feature Comparison Matrix

| Capability | OpenCrabs | Theseus `v1.97.0` | Theseus `v1.98.0` |
|---|---|---|---|
| `shell` / `search` / `repo_map` offload | Disk spill + pointer | `aci/offload-output!` | `aci/offload-output!` |
| `repl_eval`, `browser_read`, `a2a_task`, `mcp_client`, `workflow`, `shell` timeout, `telegram_extract`/`voice`, `read_session_turns` | Mixed / hard-cut | Hard-cut (`[truncated]`, bytes lost) | **Unified `aci/bounded-with-offload!`** — bounded preview + `0600` disk spill + `read_file` pointer |
| Zero-I/O fast path when under cap | In-memory | In-memory | **Zero disk I/O** when `(<= (count raw) max-chars)` |
| Automatic cleanup of spilled files | Manual / TTL | `self-heal` TTL GC on `state/tool-outputs/` | Reuses exact same `state/tool-outputs/` + `self-heal` TTL GC |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs |
|---|---|---|
| Single `aci/bounded-with-offload!` primitive in `bb-agent.aci` | Zero lost bytes across every tool, MCP call, workflow, timeout, and Telegram attachment; zero prompt bloat; preserves strict output-length contracts (`:strict-cap? true`) and existing markers; auto-cleaned by `self-heal` | Spills one `0600` file under `<home>/state/tool-outputs/` only when output actually exceeds `max-chars` |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|---|
| Raise all char caps to 500 KB | Low | Negative (blows LLM context windows & TTFT) | Reject |
| Custom pagination protocol per tool | High (8 bespoke cursor APIs) | Medium | Reject |
| One `aci/bounded-with-offload!` primitive wired into all 8 sites | Very Low (~35 LOC primitive + ~2–5 LOC/site, zero new deps) | Very High (100% lossless recovery via existing `read_file`) | **Adopt** |

## Decision

1. Add `bounded-with-offload!` in `src/bb_agent/aci.clj`.
2. Wire all 8 lossy sites (`repl.clj`, `browser_tool.clj`, `a2a_tool.clj`, `mcp_client.clj`, `workflow.clj`, `tool/process.clj`, `telegram_extract.clj`, `telegram_voice.clj`, `tool/file.clj:read-session-turns!`) onto `aci/bounded-with-offload!`.
3. Cover with Red/Green tests in `test/bb_agent/v198_lossless_truncation_offload_test.clj` and 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`164` total).
