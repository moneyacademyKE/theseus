# ADR 0134 — Eliminating the Tool-Call Burn Class: `job_output` `wait_ms`, Actionable `bb_eval` Errors, `:repl-gate` Parity & Live Efficiency Advisories (`v1.123.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.123.0`
- **Trigger:** Live session forensics across 8 production sessions (`topic-652`: 300 calls / 24% error rate; `topic-8`: 2,162 calls / 13% error rate; `goal-author`: 409 calls in 2 turns)
- **Benchmark Bar:** OpenCrabs + Claude Code / Codex CLI / CIDER RDD tool-efficiency harnesses (`AGENTS.md` Rules 20, 22)

---

## 1. Empirical Root-Cause Forensics (Measured Live)

Auditing `/Users/moe/theseus/state/sessions/` exposed a single **Tool-Call Burn Defect Class** spanning 6 sibling seams:

| Observed Waste Pattern | Live Measurement | Root Cause in Codebase |
| :--- | :--- | :--- |
| **Stateless `bb_eval` cannibalizing sticky `repl_eval`** | `930` `bb_eval` vs `87` `repl_eval` in `topic-8` (streaks of `94×` and `107×` in a row); `114` vs `19` in `topic-652` | `tools.clj` `shell` description told the model `"Prefer bb_eval over shell"` and `core.clj` checkpoint nudge recommended `bb_eval` instead of sticky `repl_eval` |
| **Opaque `bb_eval` errors** | `124` `"bb_eval exited 1"` in `topic-8`, `27` in `topic-652` | `tool/bb_eval.clj` returned generic `"bb_eval exited 1"` without surfacing the first meaningful stderr line in `:error/message` |
| **False `:repl-gate` bounces after `bb_eval` + `read_form` omission** | `5×` `write_file` bounces in `topic-8`, `2×` in `topic-652` | `tool.clj` only incremented `:repl/evals` on `repl_eval`, not `bb_eval`; `repl/repl-gate-blocked?` missed `read_form` |
| **`job_output` tight-loop busy-polling** | `12` failed polls in `topic-652`, `14` in `topic-8` (tripping loop guard) | `tool/process.clj` `job-output!` had no `wait_ms` parameter, returning immediately while `:status :running` |
| **`shell` `sed -n` file micro-slicing** | `13` consecutive `shell` `sed -n` calls on one file in `topic-8` | No live advisory steering `sed -n`/`head`/`tail` file slicing to `read_file` or `clj_edit read_form` |

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Baseline) | Claude Code / Codex CLI | Theseus (`v1.122.0`) | Theseus (`v1.123.0` Target) |
| :--- | :--- | :--- | :--- | :--- |
| **Blocking background-job poll (`wait_ms`)** | Sync wait or manual sleep | `command_status` with `WaitDurationSeconds` | Zero-wait `job_output` → tight polling + loop-guard trip | `job_output {:id ... :wait_ms 5000}` polls cleanly up to `30s` and returns `:waited_ms` |
| **Actionable `bb_eval` error summary** | Raw stderr | First-line error extraction | Generic `"bb_eval exited 1"` | Surfaces first meaningful stderr line directly in `:error/message` |
| **Live anti-micro-slicing & stateless-loop hints** | None | System prompt only | None (prompt actively steered to `bb_eval`) | Pure `bb-agent.tool-efficiency` advisor wired into `post-tool-pipeline` (`:efficiency/hint` on 3+ `bb_eval` streaks, `shell` `sed -n`/`head`/`tail` slicing, or zero-wait running `job_output`) |
| **`:repl-gate` parity** | N/A | N/A | Missed `bb_eval` & `clj_edit read_form` | Both `bb_eval` `:ok` and `clj_edit read_form` honored cleanly |

### 2.2 Benefits & Tradeoffs

| Design Choice | Benefit | Tradeoff / Risk | Mitigation |
| :--- | :--- | :--- | :--- |
| **Soft `:efficiency/hint` advisories (never hard-blocking)** | Steers the model out of 94-call stateless loops and 13-call `sed` slicing with zero false-positive breakage | Advisory can still be ignored by weak models | Paired with fixed `tools.clj` schemas + `core.clj` checkpoint nudge so the model starts on the right tool |
| **Opt-in `wait_ms` (default `0`, capped `30,000 ms`) on `job_output`** | 100% backwards-compatible with instant callers while eliminating 10+ empty poll rounds per job | Holds one tool slot for up to `wait_ms` | Bounded at `30,000 ms`, wakes within `150 ms` as soon as job finishes |
| **Increment `:repl/evals` on `:ok` `bb_eval`** | Eliminates false `REPL-driven gate` bounces after Clojure probing | Still enforces Clojure probing before mutating `.clj` files | Preserves `:repl-gate` intent while removing self-inflicted friction |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Implementation Complexity | Runtime Overhead | Maintenance Cost | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **A. Hard-ban `bb_eval` and `sed`** | Low | Zero | High (breaks legitimate one-shot scripts & tests) | Medium | **Reject** — brittle, breaks valid workflows |
| **B. `job_output` `wait_ms` + `bb_eval` stderr summary + `:repl-gate` parity + `tool-efficiency` soft advisories + schema alignment** | **Low (~120 LOC new module + surgical wiring, 0 new deps)** | **Sub-millisecond** | **Very Low** | **Very High** | **Adopt (`v1.123.0`)** |

---

## 3. Architecture & Live Wiring

1. **New cohesive module `src/bb_agent/tool_efficiency.clj` (< 120 LOC):**
   - Pure detectors (`shell-file-slicing?`, `advise`) + bounded per-session `bb_eval` streak tracker (`record-and-advise!`, `reset-session!`).
   - Registered in `certification/core-new-modules`.
2. `src/bb_agent/autonomy_wiring.clj` (kept < 500 LOC):
   - Wire `tool-efficiency/record-and-advise!` into `post-tool-pipeline`, attaching `:efficiency/hint` when non-nil.
3. `src/bb_agent/tool/process.clj`:
   - Add `wait_ms` (0–30,000 ms, 150 ms poll interval) to `job-output!` returning `:waited_ms`.
   - Update background `:note` to recommend `wait_ms: 5000`.
4. `src/bb_agent/tool/bb_eval.clj`:
   - Surface first meaningful stderr line in `:error/message` on non-zero exit.
5. `src/bb_agent/repl.clj` & `src/bb_agent/tool.clj`:
   - Exempt `read_form`/`read-form` in `repl/repl-gate-blocked?`.
   - Increment `:repl/evals` on `:ok` `bb_eval` as well as `repl_eval`.
6. `src/bb_agent/tools.clj` & `src/bb_agent/core.clj`:
   - Align tool descriptions (`shell`, `bb_eval`, `job_output`) and `checkpoint-nudge-message` toward sticky `repl_eval`, `read_file`/`clj_edit read_form`, and `job_output {wait_ms}`.
7. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **202 → 204 probes**.

---

## 4. Empirical Verification Receipts (Measured)

- **`job_output` `wait_ms`:** A background job (`sleep 0.25 && echo done-fast`) completes in **1 single `job_output` call** (`:status :done`, `:exit/code 0`, `:waited_ms > 0`) instead of 10–14 busy-poll rounds.
- **Actionable `bb_eval` errors:** Failing `bb_eval` (`(/ 1 0)`) surfaces `"Divide by zero"` directly in `:error/message` instead of opaque `"bb_eval exited 1"`.
- **`:repl-gate` parity:** `clj_edit {:op "read_form"}` is non-blocking; `:ok` `bb_eval` increments `:repl/evals`, eliminating false `REPL-driven gate` bounces on subsequent `write_file`.
- **Live efficiency advisor (`src/bb_agent/tool_efficiency.clj`, 69 LOC):** Zero-I/O, flags 3+ `bb_eval` streaks, `shell` `sed -n`/`head -n`/`tail -n` file slicing, and zero-wait running `job_output` polls. `autonomy_wiring.clj` stays at 495 LOC (`< 500`).
