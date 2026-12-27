# ADR 0296 — End-to-End Hybrid Wiring & the Leaf Schema DAG (`v2.94.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.94.0`

## Context

The v2.93.0 modules existed and were tested, but they were not reachable from the product. `discover_tools` did not advertise the Blood schemas, `bb.edn` had no Blood tasks, Telegram had no `/blood` command, and operators had no empirical reference — the capability existed in the tree but not in the surface.

The wiring attempt also exposed a require cycle: `tool.common → tools → blood-schema → blood → tool.common`, caught by Worker 3. The schema layer could not be wired into `tools.clj` while the tool layer still depended on the schema layer for its action enums. The fix had to make one node a pure leaf — a node that depends on nobody — so the dependency edge points one way.

## Decision

1. Wire `discover_tools` (`src/bb_agent/tools.clj`, `src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`): the `blood_bankai` and `blood_unison` schemas join `tools/definitions` and `tools/optional-tools`. `bankai-actions` and `unison-actions` move into the pure leaf `blood_schema.clj` (re-exported by `tool/blood.clj`), eliminating the `tool.common → tools → blood-schema → blood → tool.common` require cycle caught by Worker 3.
2. Add Babashka tasks (`bb.edn`): `blood:doctor`, `blood:bench` (`-- N`), and `blood:repl` (single-shot or stateful stdin loop; exits `1` when the evaluation is not `:ok?`).
3. Wire the Telegram `/blood` command (`src/bb_agent/telegram_intake.clj`): `/blood` — including `/blood@theseus_bot` — dispatches to `blood-chat/handle-command!` with `/beads`-equivalent operator gating (`doctor`/`help` open; `repl`/`bankai`/`unison` operator-only) and per-session REPL state.
4. Publish `docs/BLOOD_HYBRID.md`: a complete 366-line empirical reference covering the architecture, all 10 modules, the measured cold-startup benchmarks, `/blood` usage, the `blood-repl`, the Code Mode `bindings-map`, and the zero-dep degradation contract.
5. Ship with receipts: `bb-agent.tool-blood-schema-wiring-test` + `bb-agent.tool-blood-schema-test` + `bb-agent.tool-blood-test` + `bb-agent.blood-telegram-wiring-test` + `bb-agent.blood-chat-test` → `60` tests, `522` assertions, `0` failures, `0` errors; live `bb blood:doctor`, `bb blood:bench -- 2`, and `bb blood:repl "assert 1u64 == 1u64"` → all exit `0`; `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`). Built via a 4-worker swarm.