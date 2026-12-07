# ADR 0111 — v1.95.0: Real 7-Slot Context Telemetry, Tool-Schema Token Accounting & Model-Aware Context-Window Rot Scoring

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.95.0`
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal (live production telemetry bug fix)
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context & Live Production Receipt

Inspecting the live 3.57 MB `gleamunison` session (`/Users/moe/theseus/state/sessions/telegram--1004253270604-topic-161.edn`) revealed that **every single turn** recorded completely bogus `:context/telemetry`:

```clojure
{:account {:slots {:system {:tokens 0} :rules {:tokens 0} :tools {:tokens 1}
                   :repo-map {:tokens 0} :memory {:tokens 0} :history {:tokens 0}
                   :scratchpad {:tokens 0}}
           :total-tokens 1 :prefix-tokens 1 :window-tokens 200000 :utilization 5.0E-6}
 :rot {:score 100 :band :healthy}}
```

Root causes in `src/bb_agent/autonomy_wiring.clj` (`enrich-turn-context`) and `src/bb_agent/core.clj` (`run-turn!`):

1. `enrich-turn-context` passed `:tools (count filtered-tools)` (an integer, e.g. `24`) instead of the actual `filtered-tools` definitions — causing `(cb/estimate-tokens 24)` to return `1` token instead of ~`3,500` tokens.
2. `enrich-turn-context` hardcoded `:history ""` and ignored `brain-ctx`, `skills-ctx`, `memory-matches`, `semantic-ctx`, `plan-ctx`, and `history-messages` because it ran before `core.clj` assembled `init-messages`.
3. `enrich-turn-context` hardcoded default `:window-tokens 200000` instead of resolving the actual serving model's context window via `compression/model-context-tokens` (e.g., `128,000` for `infered/auto`, `64,000` for `deepseek`).
4. As a result, utilization was always reported as `0.0005%` and rot-health was permanently `100 / :healthy` — blinding Context Meter, rot detection, and long-horizon diagnostics.

## Rich Hickey Gap Analysis

### Feature Comparison Matrix

| Capability | OpenCrabs | Claude Code / OpenCode | Theseus `v1.94.0` | Theseus `v1.95.0` |
|---|---|---|---|---|
| Tool-schema token accounting | Counts serialized tool defs | Counts active tool defs | Counted `(count tools)` integer (`1` token!) | **Counts real active tool definitions** (via fast zero-`pr-str` `cb/estimate-tokens`) |
| Full 7-slot turn accounting (`system`, `rules`, `tools`, `memory`, `history`, `scratchpad`) | Full prompt accounting | Full prompt accounting | Only `extra-system` + integer `1`; `:history ""` | **All 7 live slots** wired in `core.clj` from actual `init-messages` + `history-messages` + `plan-ctx` |
| Model-aware `:window-tokens` | Model metadata table | Model metadata table | Hardcoded `200,000` | **`compression/model-context-tokens`** (overridable via `:context/window-tokens`) |
| Context-rot turn-count penalty | Tracks turn depth + util | Tracks turn depth + util | `:turns` omitted (`0`) | **Passes actual `(count hist-msgs)`** into `cb/rot-health-score` |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs |
|---|---|---|
| `aw/compute-turn-telemetry` wired in `core.clj` after `hist-msgs` & `plan-ctx` | Accurate per-turn token counts, slot shares, utilization %, and rot-health scores in `session.edn` and telemetry consumers; costs `< 0.2 ms/turn` thanks to `v1.89.0` zero-`pr-str` `estimate-tokens` | None — pure read-only accounting over already-assembled turn data |
| Fix `enrich-turn-context` `:tools`, `:history`, `:window-tokens` | Even standalone callers of `enrich-turn-context` get honest tool-schema, prompt, and model-window accounting while preserving exact 3-arity signature | None |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|
| Add a second tokenizer dependency (tiktoken) | High (violates Rule 19 zero-dep) | Medium | Reject |
| Wire existing `context-budget` + `compression/model-context-tokens` with real 7-slot values in `autonomy_wiring.clj` & `core.clj` | Very Low (~30 LOC, zero new deps, `< 0.2 ms/turn`) | Very High (fixes 100% blind production context telemetry) | **Adopt** |

## Decision

1. Add `compute-turn-telemetry` in `src/bb_agent/autonomy_wiring.clj`, fix `enrich-turn-context` to account for actual `filtered-tools`, `prompt`, and model window (`compression/model-context-tokens`), and return `:rules-text` / `:episodic-text`.
2. Wire `aw/compute-turn-telemetry` in `src/bb_agent/core.clj` right after `history-messages` and `plan-ctx` are assembled so every persisted turn records real 7-slot accounting, utilization, and rot-health score.
3. Cover with Red/Green tests (`test/bb_agent/v195_real_context_telemetry_and_rot_accounting_test.clj`) and 2 deterministic chaos probes (`158` total).
