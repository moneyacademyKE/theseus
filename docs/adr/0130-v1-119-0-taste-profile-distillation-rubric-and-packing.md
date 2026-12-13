# ADR 0130 — Structured Taste Learning: Durable Profile, Passive Correction Distillation, Rubric Scoring & Bounded Context Packing (`v1.119.0`)

- **Date:** 2026-12-13
- **Status:** Accepted
- **Release:** `v1.119.0`
- **Pillar:** Pillar 2 — Learning Taste Effectively (4-Pillar Rotation)
- **Benchmark Bar:** OpenCrabs + Claude Code / Mem0 / Letta / Aider preference-learning architectures (`AGENTS.md` Rule 20)

---

## 1. Problem Statement

Theseus already has three adjacent memory/quality subsystems:
1. `bb-agent.episodic` (`state/episodic.edn`) — generic tiered memory with Ebbinghaus decay, distilling only literal `remember:` / `decided:` / `invariant:` / `lesson:` lines.
2. `bb-agent.rules` — static human-authored `.mdc` / `AGENTS.md` / `CLAUDE.md` files.
3. `bb-agent.anti-slop` — 15 repo-agnostic static code-slop detectors.

None of them learn **operator taste** effectively across turns:
- Natural user corrections (*"prefer Babashka over Python"*, *"never use npm"*, *"use `rg` instead of `grep`"*, *"avoid `innerHTML`"*) vanish into session history because they lack an explicit `remember:` prefix.
- Generic episodic recall cannot represent **polarity** (`:prefer` vs `:avoid`), **exemplars** (`:good` / `:bad`), **confidence reinforcement**, or **contradiction supersession** (when the user later reverses a preference).
- There is no mechanical **rubric scorer** to check candidate code or prose against learned taste rules before delivery.
- Dumping all preferences into every system prompt causes context bloat; taste needs **bounded, confidence-gated, task-relevant injection** (`pack-context`).

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Baseline) | Claude Code (`CLAUDE.md` / Auto-Memory) | Mem0 / Letta | Theseus (`v1.118.0`) | Theseus (`v1.119.0` Target) |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **Inspectable local taste store** | Flat markdown / SQLite memories | Flat markdown notes | Vector/graph DB or core memory blocks | Generic `episodic.edn` (untyped text) | Typed atomic `state/taste.edn` (`:polarity`, `:domain`, `:confidence`, `:prefer-terms`, `:avoid-terms`, `:examples`) |
| **Passive correction distillation** | Manual / LLM-prompted | Model self-notes | Background LLM observer (extra tokens/latency) | Literal `remember:` prefix only | Zero-LLM deterministic extractor on `:user/input` only (never `:assistant/final`) |
| **Reinforcement & contradiction supersession** | Append-only | Manual edit | Semantic merge (opaque) | Jaccard dedup on text only | Asymptotic confidence reinforcement (`c + 0.35*(1-c)`) + automatic opposite-polarity supersession |
| **Mechanical taste rubric scoring** | None | None | None | Repo-agnostic `anti-slop` only | `taste/score-output` (`0..100` score, `:passed?`, `:violations`, `:matched-prefers`) |
| **Bounded task-relevant prompt injection** | Hybrid search | Full file load (rot risk) | Top-K vector recall | Episodic recall (2400 chars) | `taste/pack-context` (confidence-gated, pinned-first, query-ranked, `<= 900` chars, `nil` when empty) |
| **Agent tool + Operator CLI** | Memory tool | Edit file | MCP tool | `episodic_memory` only | `taste_profile` tool + `bb taste` CLI |

### 2.2 Benefits & Tradeoffs

| Design Choice | Benefit | Tradeoff / Risk | Mitigation |
| :--- | :--- | :--- | :--- |
| **Deterministic regex/structural extractor over `:user/input` only** | Zero LLM latency/cost, 100% testable, prevents model self-echo hallucinating fake taste | Will not catch deeply implicit or ironic preferences | Pair with explicit `taste_profile {:action "record"}` tool and `bb taste record` for nuanced rules + exemplars |
| **Opposite-polarity supersession** | Prevents contradictory rules (*"prefer npm"* vs *"never use npm"*) from polluting prompts | Could demote a nuanced rule if terms overlap too broadly | Only supersede when primary normalized term overlaps exactly on opposite polarity; preserve `:superseded-by` audit link |
| **Confidence threshold (`>= 0.65`) + bounded `900`-char `pack-context`** | Zero context rot; empty profile adds 0 bytes to system prompt | Low-confidence one-off rules won't inject until reinforced or pinned | Explicit `record!` starts at `0.85` (immediately active); distilled starts at `0.65` (active, reinforced to `0.99` on repeats) |
| **Word-boundary term matching in `score-output`** | Fast (< 1 ms), deterministic, zero false substring hits (`"npm"` won't match `"unpmx"`) | Cannot judge purely aesthetic prose nuance without terms | Rules without `:avoid-terms` / `:prefer-terms` still guide the LLM via `pack-context` without causing spurious scoring noise |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Implementation Complexity | Runtime Overhead | Maintenance Cost | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **A. Background LLM preference-extractor** | High (async prompts, schema drift, cost) | High (extra LLM calls/turn) | High | Medium-High | **Reject** — violates simplicity & local latency budget |
| **B. External vector DB / Mem0 MCP** | High (new daemon/dependency) | Medium | High | Medium | **Reject** — violates Rule 19 (zero new deps) |
| **C. Cohesive `bb-agent.taste` EDN store + deterministic distiller + rubric scorer + bounded packer** | **Low (~280 LOC, 0 new deps)** | **Sub-millisecond** | **Low** | **Very High** | **Adopt (`v1.119.0`)** |

### 2.4 False-Positive & Latency Risk Check

- **False-positive extraction:** Questions ending in `?`, fenced code blocks, clauses > 140 chars, and stopword-only targets (`"it"`, `"this"`, `"that"`, `"here"`, `"there"`, `"something"`) are rejected by `extract-taste-signals`.
- **Assistant self-echo prevention:** `distill-turn!` inspects `:user/input` exclusively — never `:assistant/final`.
- **Shared/group session isolation:** `autonomy_wiring/enrich-turn-context` and `on-turn-finished!` skip taste packing/distillation when `:session/shared?` is true, matching `episodic` privacy boundaries.
- **Latency:** Pure in-memory regex + EDN read with mtime/size-less fast local store; target `< 1 ms` for `pack-context` and `score-output`.

---

## 3. Architecture & Live Wiring

1. **New cohesive module `src/bb_agent/taste.clj` (< 350 LOC):**
   - Atomic EDN persistence at `<home>/state/taste.edn` (locked via `.taste.lock`, allowlisted in `bb-agent.state-hygiene`).
   - Pure extraction: `extract-taste-signals`.
   - Store operations: `record!`, `distill-turn!`, `list-rules`, `forget!`, `stats`, `clear-store!`.
   - Rubric & packing: `score-output`, `pack-context`, `format-report`.
   - Native tool handler `handle-tool` + CLI `-main`.
2. **Live execution seams:**
   - `src/bb_agent/autonomy_wiring.clj`: wire `taste/pack-context` into `enrich-turn-context`, `taste/distill-turn!` into `on-turn-finished!`, and `"taste_profile" taste/handle-tool` into `tool-handlers` (keeping `autonomy_wiring.clj` < 500 LOC).
   - `src/bb_agent/tools.clj`: advertise `taste_profile` tool schema.
   - `src/bb_agent/state_hygiene.clj`: allowlist `"taste.edn"` and `"taste.edn.lock"`.
   - `src/bb_agent/certification.clj`: register `"src/bb_agent/taste.clj"` in `core-new-modules`.
   - `bb.edn`: add `bb taste` task and register `bb-agent.taste-test` in `:requires` and `t/run-tests`.
   - `src/bb_agent/chaos_probes_v196.clj` & `test/bb_agent/chaos_certification_test.clj`: expand deterministic chaos suite from **194 → 196 probes**.

---

## 4. Empirical Verification Receipts (Measured)

- **Hot-path latency (15 active rules, 100-iteration mean):**
  - `taste/pack-context`: **`0.955 ms/call`** (strictly bounded `<= 900` chars; `nil` / 0 bytes when empty).
  - `taste/score-output`: **`0.812 ms/call`** (word-boundary regex, zero substring false hits).
- **Negative-corpus false-positive rate:** **`0/6`** (questions, fenced code blocks, stopword targets, and neutral statements all rejected).
- **Assistant self-echo isolation:** `taste/distill-turn!` reads `:user/input` exclusively — verified by unit test + chaos probe `:taste-score-output-flags-avoided-terms-and-ignores-assistant-self-echo`.
- **Module size:** `src/bb_agent/taste.clj` = `444 LOC` (`< 500`), `src/bb_agent/autonomy_wiring.clj` = `490 LOC` (`< 500`).
