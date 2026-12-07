# ADR 0116 — Per-Turn Hot-Path Sound `(mtime, size)` Caches for `skill`, `brain`, and `session/list-metadata` (`v1.100.0`)

- **Status:** Accepted
- **Date:** 2026-12-08
- **Pillar:** A — Speed & Hot-Path Profiling

## Context

Profiling the live per-turn and per-snapshot hot paths on `/Users/moe/theseus/theseus` measured three dominant redundant-I/O bottlenecks:

| Hot Path | Baseline (`v1.99.0`) | Root Cause |
|---|---|---|
| `skill/discover-all-skills` | **`10.28 ms/op`** | Walks skill dirs, calls `fs/directory?` + `fs/regular-file?`, and `slurp`s + regex-parses every `SKILL.md` on every call. |
| `session/list-metadata` | **`3.87 ms/op`** | Walks `state/session-metadata/*.edn` and `slurp`s + `edn/read-string`s every metadata file on every Web Deck poll / `/sessions`. |
| `brain/load-brain-context` | **`2.04 ms/op`** (`×2` per turn = `4.08 ms`, driving `aw/enrich-turn-context` at `2.10 ms/op`) | Runs `fs/glob` 3×, `slurp`s every brain `.md` + entire append-only ledgers (`improvements.md`, `wins.md`) + every `brain/knowledge/*.md` on every turn. |

## Rich Hickey Gap Analysis

Benchmark bar: **OpenCrabs** (plus Claude Code and Cursor harness patterns; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20).

### Feature Comparison Matrix

| Capability | OpenCrabs | Claude Code / Cursor | Theseus (`v1.99.0`) | Theseus (`v1.100.0`) |
|---|---|---|---|---|
| Skill catalog discovery | Pre-indexed in memory / DB | Cached per workspace | Full dir walk + `slurp` + regex every call (`10.28 ms`) | `java.io.File/.listFiles` + per-file `(mtime, size)` cache |
| Brain / onboarding context assembly | Cached system prefix | Cache-stable prefix (`CLAUDE.md`) | 3× `fs/glob` + full ledger `slurp` every turn (`2.04 ms`) | Single-pass `File/.listFiles` dir fingerprint `(name, mtime, size)` cache |
| Session metadata listing | SQLite indexed query | In-memory session index | Full `slurp` + `edn/read-string` per file every poll (`3.87 ms`) | Per-file `(mtime, size)` cache + write-through on `save-metadata!` |
| Multi-home test isolation | Separate DB path | N/A | Always reads fresh | Keyed by absolute file/dir path (zero cross-home leakage) |

### Benefits vs. Tradeoffs

| Dimension | Benefit | Tradeoff / Mitigation |
|---|---|---|
| **Latency** | Cuts ~14 ms/turn of redundant disk I/O + EDN/regex parsing to sub-millisecond stat checks. | Small bounded in-memory atoms (`<= 512` files / `<= 32` dirs). |
| **Soundness** | Every call validates exact `(mtime, size)` via `java.io.File` (no TTL staleness window); `save-metadata!` updates/evicts immediately; corrupt files are never cached. | Sub-millisecond external rewrite with identical byte length could theoretically collide on coarse FS clocks; `save-metadata!` writes through directly. |
| **Zero new deps** | Pure `java.io.File` + Clojure `atom`. | Zero `bb.edn` changes. |

### Complexity vs. Utility Matrix

| Optimization | Complexity | Utility | Verdict |
|---|---|---|---|
| `skill/discover-skills` per-file `(mtime, size)` cache | Low | Very High (`10.28 ms` hot path) | **Ship** |
| `brain/load-brain-context` dir-fingerprint cache | Low | Very High (`2.04 ms × 2`/turn) | **Ship** |
| `session/read-metadata-file` + `list-metadata` cache | Low | High (`3.87 ms`/poll) | **Ship** |

## Decision

Add bounded, path-keyed `(mtime, size)` caches using `java.io.File/.listFiles` in `bb-agent.skill`, `bb-agent.brain`, and `bb-agent.session`, with write-through on `session/save-metadata!` and zero caching of parse errors.

## Empirical Before/After Micro-Benchmark Receipts

Measured on `/Users/moe/theseus/theseus` (Apple Silicon macOS, Babashka, warm runs after 2-op warmup):

| Hot Path | Before (`v1.99.0`) | After (`v1.100.0`) | Speedup |
|---|---:|---:|---:|
| `brain/load-brain-context` | `2.04 ms/op` | **`0.097 ms/op`** | **`21.0×`** |
| `skill/discover-all-skills` | `10.28 ms/op` | **`0.559 ms/op`** | **`18.4×`** |
| `session/list-metadata` | `3.87 ms/op` | **`0.669 ms/op`** | **`5.8×`** |
| **Combined total** | **`16.19 ms`** | **`1.33 ms`** | **`12.2×`** |

## Verification & Micro-Benchmark Plan

1. Red/Green TDD in `test/bb_agent/v1100_hot_path_caches_test.clj` verifying cache hit (zero redundant parses), exact invalidation on edit/add/delete, corrupt-file non-caching, and isolated temp `config/home`.
2. Capture empirical before/after micro-benchmark numbers for all 4 hot paths (`skill/discover-all-skills`, `brain/load-brain-context`, `aw/enrich-turn-context`, `session/list-metadata`) and record in this ADR + `CHANGELOG.md`.
3. Register in `bb.edn` (`test-roster` 265/265) and expand `bb chaos` (`166` → `168` probes).
4. Full bare verification sweep + `bb certify` (`100/100` Grade `A+`).
