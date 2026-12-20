# ADR 0222 — v2.21.0: Watermarked Background "Dreaming" Consolidation (`bb dream`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 / Pillar 3 — Learning Taste & RSI (ported from `openclaw/openclaw` background memory dreaming; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Theseus already has high-leverage consolidation primitives spread across three separate commands (`bb taste backfill`, `bb taste prune`, `bb taste sync`, `bb crystallize backfill`, `bb crystallize prune`, `bb crystallize sync`), but no single watermarked, idempotent background pass that runs them together over newly modified human sessions.

## 2. Rich Hickey Gap Analysis

| Capability | OpenClaw (`memory` dreaming) | Theseus `v2.20.0` | Theseus `v2.21.0` (`bb dream`) |
|---|---|---|---|
| **Unified background consolidation** | Yes (Node daemon + LLM) | Separate manual CLI commands | Single `bb dream [--dry-run] [--force]` pass |
| **Incremental watermark** | SQLite cursor | Full re-scan every time | Atomic `state/dream-state.edn` (`:last-run-ms`, `:runs`) |
| **Zero-LLM deterministic pass** | Requires LLM calls | N/A | **0 LLM tokens** — taste distillation + stale prune + crystallizer recovery + low-efficacy prune + dual markdown sync |
| **Dry-run preview** | No | Per-tool only | `bb dream --dry-run` previews all deltas without mutating stores or watermark |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Compose existing `taste-loop` + `crystallizer` under an atomic watermark (`src/bb_agent/dream.clj`)** | 1 | 5 | Zero duplicated logic, zero LLM cost, idempotent re-runs skip already-dreamed sessions in `< 5 ms` | Skips mega-sessions `> 12 MB` and automated cron/RSI logs automatically |

## 4. False-Positive & Latency Risk Check

- **Idempotency:** Second `dream!` run with no newer human sessions scans `0` files and finishes in `< 5 ms`.
- **Dry-run safety:** `:dry-run? true` never writes `dream-state.edn`, `taste.edn`, `recipes.edn`, or `brain/knowledge/*.md`.

## 5. Recommendation

Create `src/bb_agent/dream.clj`, add `bb dream` task + register `bb-agent.dream-test` in `bb.edn`, add `test/bb_agent/dream_test.clj`, and add deterministic chaos probe `:dream-consolidates-recent-human-sessions-and-advances-watermark` (`256/256`).
