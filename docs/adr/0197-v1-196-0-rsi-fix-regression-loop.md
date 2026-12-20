# ADR 0197 — Close the RSI Post-Fix Regression Feedback Loop (`v1.196.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Benchmark Bar:** OpenCrabs + 2025/2026 closed-loop self-improving coding agent governance (Project Chrysalis / ELITE / institutional-memory rollback patterns)

---

## Context

In `v1.157.0` (ADR 0159) and `v1.161.0` (ADR 0163), Theseus gained `rsi_evidence/collect!` and `bb rsi track-fix <id> <deployed-at>` to measure before/after tool error rates and receipt failure signatures across equal-duration windows. However, in `src/bb_agent/rsi.clj`:

- `rsi/cycle!` collected `observed` (`{:daily ... :fixes [...]}`) and formatted `evidence-lines` for `digest.md`,
- **but never fed measured post-fix regressions (`:regressed-tools`, `:worsened` signatures, or `:new` signatures on `:measured-window` fixes) back into `rsi/analyze` or `rsi/propose!` (`brain/improvements.md`)**.

As a result, a deployed fix that empirically *worsened* a tool or introduced a new failure signature sat passively in `digest.md` without generating an actionable rollback/repair proposal.

---

## Rich Hickey Gap Analysis

### 1. Feature Comparison

| Capability | Theseus `v1.195.0` | OpenCrabs / Closed-Loop RSI Bar | Target `v1.196.0` |
|---|---|---|---|
| **Track deployed fixes (`track-fix!`)** | Persists activation markers + measures before/after windows | Tracked with post-deploy telemetry | Retained unchanged |
| **Measure tool & signature regressions** | Computed in `rsi_evidence/collect!` (`:regressed-tools`, `:worsened`, `:new`) | Surfaces regressions as first-class governance events | Retained unchanged |
| **Actionable rollback/repair proposals** | **Missing** — only rendered as prose in `digest.md` | Automatically proposes rollback/investigation into improvement backlog | **Wired into `rsi/analyze`, `rsi/propose!`, and `rsi/cycle!`** |
| **Pending / unmeasured fix safety** | Ignores `:pending` and `:invalid-marker` fixes | Never false-alarms on incomplete windows | **Strict `:measured-window` gate; zero false positives on `:pending`** |
| **Deduplication** | Exact-line dedup in `brain/improvements.md` | Deduped institutional memory | **Reuses exact-line dedup in `propose!`** |

### 2. Benefits & Trade-offs

| Aspect | Benefit | Trade-off / Risk | Mitigation |
|---|---|---|---|
| **Pure `evidence-regression-opportunities`** | Zero new I/O or deps; deterministic pure transform over `observed` | Could nag on already-reviewed regressions | Flows through `rsi/propose!` exact-line deduplication |
| **Wire `:evidence` into `rsi/analyze` & `rsi/cycle!`** | Closes the observe → analyze → propose loop automatically every RSI cycle | Could fire on noisy `:pending` windows | Only inspects fixes where `(= :measured-window (:status fix))` and at least one tool regressed or signature worsened/appeared |
| **False-positive / Latency Risk** | Zero extra disk reads or subprocesses (`observed` is already computed in `rsi/cycle!`) | Low-sample single-error noise | Preserves explicit "observed window, not proof of causation" wording and names the exact regressed tools & signatures |

### 3. Complexity vs Utility Matrix

| Option | Complexity (1–5) | Utility (1–5) | Net Priority | Decision |
|---|---:|---:|---:|---|
| Pure `evidence-regression-opportunities` wired into `rsi/analyze`, `rsi/propose!`, `rsi/cycle!` | 1 | 5 | **+4 (Critical)** | **Ship in `v1.196.0`** |
| Automatic `git revert` on regression | 5 | 2 | **-3 (Unsafe)** | **Reject** (observational window ≠ causal proof) |
| Separate regression daemon | 4 | 1 | **-3 (Bloat)** | **Reject** (`rsi/cycle!` already runs on schedule) |

---

## Decision

1. Add pure `evidence-regression-opportunities` in `src/bb_agent/rsi.clj` that converts any `:measured-window` tracked fix with `:regressed-tools`, `:worsened`, or `:new` failure signatures into a structured `:kind :fix-regression` opportunity naming the fix ID, regressed tools, and worsened/new signatures.
2. Accept optional `:evidence` in `rsi/analyze` and pass `observed` from `rsi/cycle!` into both `analyze` and `propose!`, returning `:fix-regressions` count in `rsi/cycle!` output.
3. Guard with unit tests in `test/bb_agent/rsi_empirical_test.clj` and a deterministic chaos probe in `src/bb_agent/chaos_probes_hardening.clj`.

*(Note: `v1.196.0` also ships the companion Wave A–C component retirement `-12,256` LOC, Telegram Flow Card v2 deduplication & whimsical narrative beats, and Telegram admin `channel_post` / anonymous-admin auto-registration landed on `main` since `v1.195.0`.)*
