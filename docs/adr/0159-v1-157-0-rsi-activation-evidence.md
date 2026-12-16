# ADR 0159 — Read-only RSI activation evidence (v1.157.0)

## Decision

Add `theseus rsi evidence <ISO-8601 activation timestamp>`. This is one substantial feature: an operator can check a specific rollout on demand without waiting for the daily RSI cycle or opening or modifying a fix record. The command emits EDN, compares two adjacent 24-hour half-open windows, and reports pending until the after window closes. Read-only reporting shares the scheduler's evidence aggregation; it does not change proposal state or infer causality.

| Option | Operator workflow | Benefit and tradeoff |
|---|---|---|
| [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Automatic feedback ledger and startup digest | Keeps feedback visible without a command; the documented digest is not an activation-cut comparison. |
| [OpenCode README](https://raw.githubusercontent.com/anomalyco/opencode/dev/README.md) | Operator-facing terminal UI and configurable agents | Keeps operators in the terminal; the checked README does not document matched activation evidence. |
| Do nothing | Wait for daily RSI assessment or assemble a comparison by hand | No code or on-demand scan cost; slower verification and easy to lose exposure denominators. |
| Theseus | Ask for EDN around a known activation | Small CLI and shared aggregation changes; scans existing usage and receipts at invocation, with cost proportional to inspected history. |

Recommend the shared read-only report. Missing, corrupt, or incomplete receipts must not be treated as disappearance: for the relevant tool and comparison window, require agreement with usage exposures before making an absence claim. Count agreement is not a per-call join; offsetting duplicates and omissions may still mislead. Small samples, changed traffic mix, and concurrent rollouts can also give false confidence. No significance scoring, causal attribution, indexing, background jobs, or automatic rollout decisions. Fixture latency is not a production benchmark.

Host heal dry-run and doctor exited 0; runtime was healthy. The goal-health warning shape was reproduced on synthetic workspaces and is consistent with historical artifacts, not a confirmed live failure. No live override.

## Release receipt

- **RSI — Read-only activation evidence.** `rsi evidence 2026-01-02T12:00:00Z` through the active CLI in persistent nREPL: base exited 2; candidate returned EDN with 2 hard errors / 3 calls before and 0 / 4 after. The fixture begins January 1 at 12:00Z, includes the activation instant in the after window and excludes January 3 at 12:00Z. With 1 receipt / 2 `read_file` exposures after, pre-fix replay falsely marked `read_file:old` resolved; the candidate reports it not measured and still marks `shell:old` not seen after (2 receipts / 2 calls). The pending path and unchanged fixture files are asserted by `cli-activation-evidence-is-read-only-and-matched`.
- **Ratchet:** With `HOME`, `USERPROFILE`, `THESEUS_HOME`, and `TMPDIR` set to a disposable directory, run `bb -e '(require (quote bb-agent.rsi-empirical-test) (quote bb-agent.chaos-certification-test)) (let [{:keys [fail error]} (clojure.test/run-tests (quote bb-agent.rsi-empirical-test) (quote bb-agent.chaos-certification-test))] (System/exit (if (zero? (+ fail error)) 0 1)))'`: exit 0, 10 tests / 84 assertions. For the absence gate, load a disposable copy of `rsi_evidence.clj` with only the usage-count equality in `receipt-coverage?` removed, require `bb-agent.rsi-empirical-test`, then run `clojure.test/test-vars` on `cli-activation-evidence-is-read-only-and-matched` with bound report counters and exit 1 on failure. Observed exit 1, two failures (false resolved and missing not-measured), zero errors. No production sends.
