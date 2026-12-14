# ADR 0135 — Zero-Friction Inline Model Endpoint Auto-Switch (`cx/gpt-6.2-sol` Anywhere) (`v1.124.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.124.0`
- **Benchmark Bar:** OpenCrabs + multi-provider router harnesses (`AGENTS.md` Rules 20, 22)

---

## 1. Problem Statement

Switching models mid-conversation required remembering and typing `/model <provider/model>` as a separate slash command (which also mutated global `config.edn` rather than scoping cleanly to the active session). When a user simply writes `cx/gpt-6.2-sol` (alone or inline in a prompt like `"use cx/gpt-6.2-sol to review this diff"`), on Telegram, Web Deck, CLI, or ACP, the model did not switch.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Baseline) | Slash-Command `/model` (`v1.123.0`) | Inline Auto-Switch (`v1.124.0`) |
| :--- | :--- | :--- | :--- |
| **Switch without slash command** | No | No (`/model ...` required) | Yes — any `provider/model` endpoint anywhere in a prompt switches immediately |
| **Session-scoped persistence** | Global config | Global `config.edn` | Per-session atomic `state/session-models/<sid>.edn` via `model/save-session-model!` |
| **Same-turn execution vs bare switch** | Extra turn | Extra turn | Bare `"cx/gpt-6.2-sol"` returns instant confirmation (0 LLM calls); inline `"cx/gpt-6.2-sol fix X"` switches AND runs the turn immediately on `cx/gpt-6.2-sol` |
| **Channel coverage** | Channel-specific | Telegram/Web command parser only | Wired at `core/run-turn!` — automatically covers Telegram, Web Deck, CLI, ACP, and subagents |

### 2.2 False-Positive & Safety Guards

| Potential False Positive | Mitigation |
| :--- | :--- |
| **Repo/OS file paths** (`src/bb_agent/core.clj`, `/Users/moe/x`, `./scripts/a.bb`) | Reject leading `/`, `./`, `../`, `~/`; reject file extensions (`.clj`, `.md`, `.js`, `.edn`, `.json`, `.py`, `.rs`, etc.); require known model-provider prefix or config catalog match |
| **URLs** (`https://example.com/cx/gpt-6.2-sol`) | Strip `https?://\S+` and `file://\S+` before scanning |
| **Fenced code blocks** (` ```...``` `) | Strip fenced code blocks before scanning |
| **Telegram `[Recent group history ... --- end history ---]`** | Strip group history header before scanning so a model mentioned 10 messages ago never hijacks the current turn |
| **English slash pairs** (`yes/no`, `red/green`, `input/output`) | Require known provider/router prefix (`cx`, `infered`, `zai`, `openai`, `anthropic`, `google`, `deepseek`, `xai`, `qwen`, `moonshot`, `minimax`, `openrouter`, etc.) or exact match in `(:models cfg)` / `(:provider/fallbacks cfg)` |
| **Comparative phrasing** (`"switch from infered/auto to cx/gpt-6.2-sol"`) | Select the **last** valid model endpoint in the user's message |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Complexity | Runtime Overhead | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- |
| **A. Separate regex per channel (Telegram, Web, CLI)** | Medium (drift across 4 seams) | Low | Medium | **Reject** — violates Rule 22 (fix at highest seam) |
| **B. Pure `model/extract-inline-model` + `model/maybe-auto-switch!` wired once at `core/run-turn!`** | **Low (~85 LOC, 0 new deps)** | **Sub-millisecond** | **Very High** | **Adopt (`v1.124.0`)** |

---

## 3. Architecture & Live Wiring

1. `src/bb_agent/model.clj`:
   - Atomic `save-session-model!` via `aio/write-private-file!`.
   - Pure `extract-inline-model [prompt cfg]`, `model-switch-only? [prompt model-id]`, and `maybe-auto-switch! [cfg prompt]`.
2. `src/bb_agent/core.clj`:
   - Invoke `(model/maybe-auto-switch! cfg prompt)` at the top of `run-turn!` right after `model/effective-config`.
   - Short-circuit bare switch-only prompts with an instant confirmation reply (0 LLM calls); otherwise run the turn immediately on the new model and attach `:model/auto-switched`.
3. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **204 → 206 probes**.
