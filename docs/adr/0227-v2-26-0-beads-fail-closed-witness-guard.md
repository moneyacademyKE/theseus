# ADR 0227 — v2.26.0: Fail-Closed Placeholder-Witness Guard on Beads Completion

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 / Pillar 4 — RSI & Agent Effectiveness (ported from `rexleimo/rex-harness` fail-closed evidence validation; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`beads/close-bead!` previously checked only `(and (map? witness) (boolean (seq witness)))`. Passing `{:note "TODO"}`, `{:note "TBD"}`, `{:note "placeholder"}`, `{:note "WIP"}`, or `{:note "   "}` stamped `:verification/status :verified` on a fake placeholder receipt.

## 2. Rich Hickey Gap Analysis

| Capability | `rexleimo/rex-harness` | Theseus `v2.25.0` (`beads`) | Theseus `v2.26.0` (Fail-Closed Witness Guard) |
|---|---|---|---|
| **Omitted witness (`nil`)** | Blocks | `:uncertain` (or throws under `:strict`) | Unchanged (100% backward-compatible) |
| **Explicit placeholder witness (`TODO`, `TBD`, `WIP`, `placeholder`, blank)** | Fail-closed rejection | Accepted as `:verified`! | Fail-closed rejection (`:reason :placeholder-witness`) in `beads/close-bead!` and `beads` tool `complete` |
| **Concrete receipt (`"cmd exits 0"`, `{:exit 0}`)** | Accepted | Accepted | Accepted (`:verified`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **`placeholder-witness-text?` + `valid-witness?` in `beads.clj`** | 1 | 4 | Eliminates ceremonial empty/TODO completions across CLI, Telegram, and agent tool in 20 LOC | Only rejects pure placeholder/blank values; any concrete non-placeholder receipt passes |

## 4. False-Positive & Latency Risk Check

- **Zero false positives on real receipts:** Matches whole-string placeholder tokens (`^(?:todo|tbd|tba|wip|placeholder|pending|fixme|n/a|none|\.{2,}|\?+)$`), so real receipts like `"Fixed TODO parser; bb test exit 0"` pass cleanly.

## 5. Recommendation

Add `placeholder-witness-text?` and `valid-witness?` to `src/bb_agent/beads.clj`, enforce fail-closed rejection in `close-bead!` and `tool/beads.clj` `complete!`, add unit test in `test/bb_agent/beads_test.clj`, and add deterministic chaos probe `:beads-close-rejects-placeholder-witnesses-and-accepts-real-receipts` (`261/261`).
