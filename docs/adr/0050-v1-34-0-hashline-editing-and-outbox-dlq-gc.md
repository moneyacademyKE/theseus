# ADR 0050 — Hashline Content-Addressable Editing & Outbox DLQ TTL GC (`v1.34.0`)

- **Status:** Accepted & Implementing (`v1.34.0`, 2026-12-04)
- **Deciders:** Theseus maintainers
- **Follows:** [ADR 0049](0049-v1-33-0-unicode-sanitizer-offload-gc-and-cost-pill.md)

## Context & 2026 Harness Scouting

A fresh survey of 2026 coding-agent editing harnesses (OpenPlanter / Hive Agents **`hashline`** line-anchor editing) and distributed DLQ hygiene patterns highlighted two concrete, high-ROI gaps in Theseus `v1.33.0`:

---

## Rich Hickey Gap Analysis

| Capability | OpenCrabs / 2026 Harnesses | Theseus `v1.33.0` | Gap & Impact |
|---|---|---|---|
| **Content-Addressable Line-Anchor Editing (`hashline`)** | Annotates read lines as `<line>:<4-hex>\| <text>`; edits target `start_anchor`/`end_anchor` (`"14:a3f9"`), eliminating whitespace/ambiguity retries AND rejecting stale edits immediately when a file shifts | `edit_file` supports exact/fuzzy `old_text` (ambiguous on repeated blocks, brittle on indentation) or raw `start_line`/`end_line` (**zero staleness verification**) | Blind line-range edits can silently overwrite shifted lines; exact `old_text` wastes retries on indentation/duplicate blocks |
| **Outbox Dead-Letter Queue (DLQ) TTL Hygiene** | Bounded DLQ retention expires stale dead letters after a configured horizon while keeping recent failures inspectable | `outbox.clj` only has `dead-count` and `replay-dead!`; `533+` old dead-letter files accumulate indefinitely in `state/outbox/dead/` | Live `doctor/runtime-health` stays permanently red/noisy from months-old dead letters |

---

## Benefits & Tradeoffs

1. **Hashline Editing (`bb-agent.hashline` + `tool/file.clj` + `tools.clj`):**
   - *Benefits:* O(1) disambiguation on duplicate code blocks, zero whitespace reproduction burden, and fail-closed staleness protection (returning fresh hashlined context on mismatch so recovery takes 1 turn). Strictly opt-in (`:hashlines true` on `read_file`; `:start_anchor`/`:end_anchor` on `edit_file`), so 100% backward-compatible with all existing callers and tests.
   - *Tradeoffs:* Adds a ~95-LOC pure module; models must opt in via `hashlines: true` or pass anchors.
2. **Outbox Dead-Letter TTL Pruning (`outbox/prune-dead!` + `self_heal.clj` + `telegram_intake.clj`):**
   - *Benefits:* Keeps recent dead letters (< 14 days default) intact for inspection/replay while automatically retiring ancient dead-letter files during `self_heal/heal! {:apply? true}` or `/outbox prune`.
   - *Tradeoffs:* Expired dead letters older than 14 days are deleted rather than archived (recent 14-day window is ample for operational triage).

---

## Complexity vs. Utility Matrix

| Pillar | Footprint | Complexity | Operational Utility | Choice |
|---|---|---|---|---|
| `bb-agent.hashline` + `read_file`/`edit_file` wiring | ~95 LOC module + ~25 LOC in `tool/file.clj` + schema in `tools.clj` | Low (pure functions) | Very High (eliminates stale line-range corruption & edit retry loops) | **Ship now** |
| `outbox/prune-dead!` + `self_heal` + `/outbox prune` | ~30 LOC in `outbox.clj` + ~15 LOC in `self_heal.clj` + `/outbox prune` | Very Low | High (eliminates unbounded DLQ growth) | **Ship now** |

## Actionable Decision

Ship both upgrades as **`v1.34.0`** via Red/Green TDD, expand `bb chaos` from `35` to **`37`** deterministic probes (`hashline-staleness-rejects-drift`, `outbox-dead-letter-ttl-prune`), register `src/bb_agent/hashline.clj` in `certification/core-new-modules`, verify `0` dead vars via `clj-kondo --analysis`, and certify `100/100 (Grade A+)`.
