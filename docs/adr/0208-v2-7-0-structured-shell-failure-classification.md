# ADR 0208 — v2.7.0: Structured Shell Failure Classification & Actionable Recovery Hints

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness
- **Benchmark Bar:** OpenCrabs + modern coding-agent shell harnesses (exit-code 127/126/137/git/bb classification; Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`shell` is the #1 error-producing tool in live telemetry (`594+` failures across top clusters), yet `tool/process.clj` (`run-shell!` and `run-verify-cmd!`) returned a flat `"Shell command failed"` with no `:failure/class` or `:failure/hint` for exit codes `127` (command not found), `126` (permission denied / not executable), `137`/`143` (OOM/signal kill), `bb` missing tasks/namespaces, `git` repo/ref errors, or shell quoting syntax errors.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Raw `sh` | LLM Retry Without Classification | Theseus `v2.6.0` (`tool/process.clj`) | Theseus `v2.7.0` (`tool/process.clj`) |
|---|---|---|---|---|
| **Failure footprint lines** | Raw stdout/stderr | Full log dump | `extract-failure-footprint` (up to 12 lines) | Preserved verbatim |
| **Exit 127 / 126 / 137 classification** | None | Model guesses / loops | None | Pure `classify-shell-failure` → `:failure/class` + `:failure/hint` |
| **Babashka & Git domain hints** | None | Extra exploration turn | None | Detects `No such task:` / `Could not locate ... on classpath` and git repo/ref errors in `<0.1 ms` |
| **Seam coverage** | N/A | N/A | `run-shell!` + `run-verify-cmd!` | Wired into `run-shell!`, `run-shell-batch!`, and `run-verify-cmd!` |
| **Latency & deps** | 0 ms / 0 deps | +1 LLM round-trip | <0.1 ms / 0 deps | Pure regex + exit-code dispatch, <0.1 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `classify-shell-failure` in `tool/process.clj`** | 1 | 5 | Zero-latency deterministic classification across 6 high-frequency failure classes; preserves `"Shell command failed"` message for 100% test compatibility | Unrecognized exit-1 app failures return `nil` (no noisy generic boilerplate) |
| **Wire into `run-shell!`, `run-shell-batch!`, and `run-verify-cmd!`** | 1 | 5 | Covers foreground shell, batch shell, and `edit_file :verify_cmd` in one unified seam | Keeps `tool/process.clj` under 500 LOC |

## 4. False-Positive & Latency Risk Check

- **Zero generic noise:** Returns `nil` for ordinary test failures (exit 1 with no 126/127/137/syntax/bb/git signature) so `:failure/footprint` stays the sole clean signal.
- **Latency:** Pure in-memory string inspection (`<0.1 ms`), runs only on non-zero exit codes.

## 5. Recommendation

Add `classify-shell-failure` to `src/bb_agent/tool/process.clj`, wire `:failure/class` and `:failure/hint` into `run-shell!`, `run-shell-batch!`, and `run-verify-cmd!`, add unit tests in `test/bb_agent/shell_failure_classification_test.clj` (registered in `bb.edn`), and add chaos probe `:shell-failure-classification-emits-actionable-hints-without-generic-noise` (`242/242`).
