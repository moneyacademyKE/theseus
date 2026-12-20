# ADR 0202 — Historical Session Training for Episodic Recovery Crystallizer (`v2.1.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement & Institutional Memory)

---

## Context

`v1.199.0` (ADR 0200) shipped the live Episodic Recovery Crystallizer (`src/bb_agent/crystallizer.clj`), which captures `[failure/key -> recovery]` trajectories going forward. However, a fresh `state/crystallized/recipes.edn` starts cold at **0 recipes**, even though `/Users/moe/theseus/state/sessions/*.edn` already holds **134 historical sessions / 2,406 turns / 2,196 verified `[failure -> recovery]` pairs**!

---

## Rich Hickey Gap Analysis

### 1. Feature Comparison

| Capability | `v2.0.0` | Target `v2.1.0` | Gap Impact |
|---|---|---|---|
| **Live `[failure -> recovery]` capture** | Active in `post-tool-pipeline` | Retained unchanged | Cold-starts at 0 recipes |
| **Historical session backfill** | Missing | **`bb crystallize backfill [--dry-run]`** mines all persisted successful turns | Instant institutional memory (~100 battle-tested recipes on day 0) |
| **Request/result arg joining** | N/A | Joins by `:tool/id` or positional alignment (`:tool/requests` ↔ `:tool/results`) | Extracts real winning commands/paths/eval patterns, never bare tool names |
| **Conflict resolution across turns** | Last-writer-wins | **Majority-vote** `[recovery-tool recovery-hint]` per `failure/key`, idempotent | Prevents one-off flukes from overwriting proven multi-win recoveries |

### 2. Benefits & Trade-offs

| Aspect | Benefit | Trade-off / Risk | Mitigation |
|---|---|---|---|
| **Successful-turn filter** | Only mines turns with non-blank `:assistant/final` so dead-end flailing never pollutes recipes | Skips partial interrupted turns | Desired precision-over-recall discipline |
| **Majority-vote + idempotent replace** | Re-running `bb crystallize backfill` never double-counts historical wins | Overwrites lower-count entries if >100 unique keys | Merges with existing recipes when needed; keeps top 100 by `:wins` |

### 3. Complexity vs Utility Matrix

| Option | Complexity (1–5) | Utility (1–5) | Net Priority | Decision |
|---|---:|---:|---:|---|
| Pure `extract-turn-recoveries` + `aggregate-recoveries` + `backfill-from-sessions!` | 1 | 5 | **+4 (High)** | **Ship in `v2.1.0`** |
| LLM-based session re-summarizer | 4 | 2 | **-2 (Slow/costly)** | **Reject** (deterministic mining runs in <1s at $0) |

---

## Decision

1. Add pure `extract-turn-recoveries`, `aggregate-recoveries`, and `backfill-from-sessions!` to `src/bb_agent/crystallizer.clj` and wire `bb crystallize backfill [--dry-run]` in `-main` and `bb.edn`.
2. Guard with unit tests in `test/bb_agent/v1199_sensor_crystallizer_test.clj` and deterministic chaos probe `:crystallizer-backfill-mines-successful-turns-with-majority-vote` (`236/236`).
3. Run `bb crystallize backfill && bb crystallize sync` on live `/Users/moe/theseus/state/sessions/` after deploy.
