# ADR 0206 — v2.5.0: Closing the Taste-Drift Loop Inside RSI (`rsi/analyze` + `propose!` + `cycle!`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Benchmark Bar:** OpenCrabs + multi-objective Pareto RSI harnesses (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`v2.2.0` (ADR 0203) wired live post-turn taste compliance telemetry into `autonomy_wiring/on-turn-finished!`, persisting per-rule `:checked`, `:violations`, and `:compliance-rate` into `state/taste.edn`. However, `bb-agent.rsi` (`analyze`, `propose!`, `cycle!`) only consumed tool/provider failures, receipt failure signatures, and post-fix regressions — it was completely blind to **taste drift** (optimizing for passing tests while repeatedly violating operator preferences).

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Metric-Only RSI | LLM-as-a-Judge Drift Audit | Theseus `v2.4.0` (`rsi.clj`) | Theseus `v2.5.0` (`taste_loop.clj` + `rsi.clj`) |
|---|---|---|---|---|
| **Failure & regression tracking** | Manual / logs | Periodic LLM review | `:tool-failures`, `:failure-signature`, `:fix-regression` | Preserved verbatim |
| **Taste-drift detection** | None | Extra LLM cost + self-preference bias | Manual `bb taste compliance` only | Automatic `:taste-drift` opportunities inside `rsi/analyze`, `rsi/propose!`, `rsi/cycle!` |
| **Small-sample noise guard** | N/A | Prompt-dependent | `min-events` for usage ledger | `min-scored` (default 5) for aggregate drift + `min-rule-violations` (default 2) for per-rule drift |
| **Deduplicated improvement feed** | None | Free-form | `brain/improvements.md` exact-line dedup | Writes deduplicated `taste-drift:` proposals into `brain/improvements.md` |
| **Latency & deps** | 0 ms / 0 deps | +1–3s / API cost | <1 ms / 0 deps | <1 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `taste_loop/taste-drift-opportunities`** | 1 | 5 | Zero-I/O pure function testable in isolation; surfaces both aggregate compliance drops (`<85%`) and repeat per-rule offenders (`>=2` violations) | Depends on `state/taste.edn` having active rules; returns `[]` cleanly when 0 turns scored |
| **Fail-open wiring in `rsi/analyze` + `rsi/cycle!`** | 1 | 5 | Closes the Pillar 2 ↔ Pillar 3 feedback loop automatically on every daily RSI cycle with `:taste-drifts` count and `brain/improvements.md` proposals | Keeps `rsi.clj` under 500 LOC by placing pure drift detection in `taste_loop.clj` |

## 4. False-Positive & Latency Risk Check

- **Noise guard:** Aggregate drift requires `>= 5` scored turns AND `>= 15%` violation rate; per-rule drift requires `>= 2` violations on the same rule ID. One-off accidental mentions never spam `brain/improvements.md`.
- **Fail-open:** Reading `state/taste.edn` is wrapped in `try/catch` inside `rsi/analyze`, so a missing or empty taste store adds `<0.5 ms` and never blocks RSI.

## 5. Recommendation

Add `taste-drift-opportunities` to `src/bb_agent/taste_loop.clj`, wire it into `rsi/analyze` and `rsi/cycle!` in `src/bb_agent/rsi.clj`, add unit tests in `test/bb_agent/taste_loop_test.clj`, and add deterministic chaos probe `:rsi-surfaces-taste-drift-opportunities-and-proposes-fixes` (`240/240`).
