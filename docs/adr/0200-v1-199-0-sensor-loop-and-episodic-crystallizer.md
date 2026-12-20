# ADR 0200 — The Self-Verifying, Self-Crystallizing Harness: Post-Edit Sensor Loop + Episodic Recovery Crystallizer (`v1.199.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillars:** Converges all 4 pillars — **RDD** (instant post-edit parse/lint/paired-test sensor), **Learning Taste** (clean craft feedback before human eyes), **RSI** (closed-loop episodic recovery crystallization from real failures), **Agent Effectiveness** (eliminating 2–4 wasted discovery rounds per edit and repeat-failure flailing)
- **Benchmark Bar:** OpenCrabs + 2026 Harness Engineering Standard (Verifier Sensors + Episodic Skill Synthesis; zero new `bb.edn` dependencies)

---

## Context — Live Telemetry Evidence (2,306 Turns / 54,000+ Tool Calls)

Inspecting live production telemetry (`rsi/digest` + `action_receipts`) surfaced two massive structural drains:
1. **High edit/eval rework tax:** `repl_eval` failed **31.2%** (`570/1,825`), `clj_edit` failed **15.9%** (`154/967`), `bb_eval` failed **10.9%** (`374/3,428`). After every `write_file`/`edit_file`/`clj_edit`, the tool returns `{:status :ok}` with zero verification — forcing the agent to burn 2–4 extra LLM rounds just to discover an unresolved symbol, typo, wrong arity, or locate the paired test file.
2. **Repeated identical failures without institutional memory:** `shell:858a753bf0ab0a3d` recurred **359 times**, `shell:3703738a445d03af` **235 times**, `bb_eval:054fd0f813221b52` **43 times**. Even when Theseus figures out how to recover from a failure signature in one session, the next session hits the exact same wall blind.

---

## Rich Hickey Gap Analysis

### 1. Feature Set Comparison

| Capability | Theseus `v1.198.0` | 2026 Frontier Harness Bar | Target `v1.199.0` |
|---|---|---|---|
| **Post-Edit Syntax & Lint Sensor** | Only scans written text fragment for anti-slop; no full-file parse or `clj-kondo` check | Immediate deterministic sensor check right inside the edit tool result | **`sensor_loop/after-edit!`** runs full-file `edamame` parse + single-file `clj-kondo` (`<200ms`) + paired test discovery inside `post-tool-pipeline` |
| **Paired Test Auto-Discovery** | Agent must `search`/`list_files` to find the matching test file | Automatic diff-to-test mapping | Attaches `:sensor/paired-test` (e.g. `bb-agent.foo-test`) automatically when the test file exists |
| **Episodic Recovery Crystallization** | Failures only log hashes to `receipts/*.jsonl` & prose to `brain/improvements.md` | Automatically captures `[failure → recovery]` pairs and reuses them live | **`crystallizer/observe-outcome!`** captures verified error→fix pairs into `state/crystallized/recipes.edn` and injects `:crystallizer/recovery-hint` directly into future matching tool errors |
| **Human-Readable Skill Sync** | Manual brainfile editing | Inspectable, versioned local playbook | `bb crystallize [status|sync]` promotes high-confidence (`wins >= 2`) recipes into `brain/knowledge/crystallized-recoveries.md` |

### 2. Benefits & Trade-offs

| Component | Benefits | Trade-offs / Risks | Mitigation |
|---|---|---|---|
| **Post-Edit Sensor Loop (`sensor_loop.clj`)** | Catches syntax errors, unresolved symbols, unused bindings, and wrong arities in the **same tool turn** (~120ms); eliminates 2–4 wasted LLM rounds per edit | Adds ~100–200ms wall time per Clojure file edit | Runs ONLY on `.clj`/`.bb`/`.cljs`/`.cljc` files; 3s hard timeout; opt-out via `:sensor/enabled? false`; gracefully skips `clj-kondo` if not on PATH |
| **Episodic Recovery Crystallizer (`crystallizer.clj`)** | Turns every solved error into permanent, zero-LLM-cost institutional memory; injects exact verified recovery hint inside the error result itself | Risk of storing noisy or secret-bearing recovery strings | Keys strictly on PII-free `action-receipts/failure-key`, scrubs recovery hints via `session/redact-secrets`, caps store at 100 highest-win recipes, and isolates test runs via `(or (live-provider? cfg nil) (:autonomy/record-in-tests? cfg))` |

### 3. Complexity vs Utility Matrix

| Option | Complexity (1–5) | Utility (1–5) | Net Priority | Decision |
|---|---:|---:|---:|---|
| Live Post-Edit Sensor Loop (`edamame` + single-file `clj-kondo` + paired test) | 2 | 5 | **+3 (Flagship)** | **Ship in `v1.199.0`** |
| Episodic Recovery Crystallizer (live capture + live error-time hint injection + `bb crystallize`) | 2 | 5 | **+3 (Flagship)** | **Ship in `v1.199.0`** |
| Full speculative git-worktree branching per edit | 5 | 3 | **-2 (Heavy)** | **Defer** (Plan Engine v2 already provides shadow-git rollback) |

---

## Decision

1. Create `src/bb_agent/sensor_loop.clj` (<200 LOC, pure + bounded subprocess): full-file parse check, single-file `clj-kondo` lint, and paired test namespace discovery.
2. Create `src/bb_agent/crystallizer.clj` (<250 LOC, atomic EDN + Markdown sync): per-session failure→recovery capture, PII-free `failure/key` indexing, live error-time `:crystallizer/recovery-hint` injection, and `bb crystallize [status|sync]` CLI.
3. Wire BOTH directly into `autonomy_wiring/post-tool-pipeline` (keeping `autonomy_wiring.clj` `<= 500` LOC) and whitelist `"crystallized"` in `src/bb_agent/state_hygiene.clj`.
4. Guard with dedicated unit suite `test/bb_agent/v1199_sensor_crystallizer_test.clj` (registered in `bb.edn`), 2 new deterministic chaos probes (`231/231`), and full `bb certify` (`100/100` Grade `A+`).
