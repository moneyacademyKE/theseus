# ADR 0221 — v2.20.0: Provenance & Taint-Gated Memory and Taste Writes

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 2 / Pillar 4 — Learning Taste & Agent Effectiveness (ported from `openclaw/openclaw` memory provenance/trust tiers; Rule 22 sibling-site defect-class repair; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`src/bb_agent/memory.clj:109` already gated long-term memory writes with `security/memory-trust-verdict` (blocking instruction-like prompt-injection payloads and unauthored tainted writes). However, its two sibling persistence seams — `src/bb_agent/episodic.clj` (`remember!`) and `src/bb_agent/taste.clj` (`record!`) — never invoked `memory-trust-verdict` and never stamped `:provenance` or clamped `:tier :core` / `:pinned? true` on untrusted `:web` / `:group` sources.

## 2. Rich Hickey Gap Analysis

| Capability | OpenClaw (`memory` trust tiers) | Theseus `v2.19.0` | Theseus `v2.20.0` (Sibling-Complete Trust Gate) |
|---|---|---|---|
| **`memory.clj` trust gate** | Yes | Yes (`memory-trust-verdict`) | Yes |
| **`episodic/remember!` trust gate & provenance** | Yes | **Missing** (no verdict, no `:provenance`) | Yes — blocks `:instruction-like` & tainted unauthored writes; stamps `:provenance` + `:trust-tier`; clamps `:web`/`:group` to `:working`, `:pinned? false` |
| **`taste/record!` trust gate & provenance** | Static MD | **Missing** (no verdict, no `:provenance`) | Yes — blocks `:instruction-like` & tainted unauthored rules; stamps `:provenance`; clamps `:pinned? false` for `:web`/`:group` |
| **Zero new deps & LOC ceiling** | No (Node/SQLite) | Yes | Yes (`taste.clj <= 500 LOC`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Unify `security/memory-trust-verdict` across `memory`, `episodic`, and `taste`** | 1 | 5 | Closes delayed prompt-injection memory/taste poisoning across the entire persistence class in < 30 LOC; zero extra LLM calls | Returns `{:blocked? true :reason ...}` on rejected writes instead of throwing on untrusted turns (callers stay fail-safe) |

## 4. False-Positive & Latency Risk Check

- **Clean human writes unaffected:** When `:exposure` is clean/absent and text is non-adversarial, `memory-trust-verdict` returns `{:allowed? true}` in microseconds.
- **Backward compatibility:** Existing callers omitting `:provenance` default to `:manual` / `:explicit` (`:trust-tier :trusted`).

## 5. Recommendation

Wire `security/memory-trust-verdict`, `:provenance`, `:trust-tier`, and untrusted `:core`/`:pinned?` clamping into `episodic/remember!` and `taste/record!`, add unit tests in `test/bb_agent/taste_loop_test.clj`, and add deterministic chaos probe `:episodic-and-taste-block-prompt-injection-and-clamp-untrusted-provenance` (`255/255`).
