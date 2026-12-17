# ADR 0167: Reconcile RSI receipt attribution (v1.165.0)

- Status: Accepted
- Pillar: RSI

## Problem

Equal per-tool totals in the usage log and receipt ledger are not enough to compare failure signatures across two windows. A receipt from another session, or a disagreement about whether the tool succeeded, can keep the totals equal and make an unrelated failure look resolved. The activation report and the daily report used that same decision.

## Options

| Approach | Benefit | Cost or limitation |
|---|---|---|
| Keep comparing totals | No extra aggregation | Can declare a failure resolved when the underlying rows disagree |
| [OpenCrabs rolling debug logs](https://github.com/opencrabs/opencrabs/blob/4e857198bf0d1e6e2e1db40ede049dd4a3f91ec3/README.md#-debug-and-logging) | Opt-in, inspectable execution history with automatic retention | Useful for human diagnosis; rolling debug logs are not a reconciliation between our two sources |
| [OpenTelemetry log trace context](https://github.com/open-telemetry/opentelemetry-specification/blob/f881352eda513ec208dc324f5436803912dda9e3/specification/logs/data-model.md#trace-context-fields) | `TraceId` and `SpanId` can identify a specific execution context | End-to-end call tracing would require new producers, identity propagation, and a migration |
| Match observed counts by tool, session, and outcome | Uses existing data; makes disagreement explicit in both reports | One additional linear aggregation per window; storage grows with distinct tool/session/outcome combinations |

## Decision

Use the same reconciliation for daily and activation evidence. Compare signatures only when both windows have complete sources, nonzero exposure, complete receipts, and matching session/outcome counts. Report why each tool was excluded and show the matched-tool denominator in the daily summary. Aggregate tool rates remain independent of whether signature attribution can be measured.

This is one substantial reporting fix: the evidence used to judge whether changes worked stops turning disagreements between its sources into successes. Matching group counts cannot prove a one-to-one call join. Missing session data and timestamps that put the two streams in different windows can suppress comparisons, deliberately preferring an unmeasured result to a false resolution. No trace backend, new dependency, format migration, or latency claim: the extra work is in report generation, not tool execution, and production latency was not measured.

## Reproduce

From the candidate, run `bb -cp src:test -e '(require (quote bb-agent.rsi-empirical-test)) (let [{:keys [fail error]} (clojure.test/run-tests (quote bb-agent.rsi-empirical-test))] (System/exit (if (zero? (+ fail error)) 0 1)))'`. The suite uses a temporary data home. To run the absence check, export the baseline source with `git show 2bb2da54:src/bb_agent/rsi_evidence.clj > /tmp/rsi-evidence-baseline.clj`; in a fresh `bb -cp src:test -e` process require the same namespace, then `(load-file "/tmp/rsi-evidence-baseline.clj")` and use `clojure.test/test-vars` on `bb-agent.rsi-empirical-test/equal-receipt-totals-do-not-prove-attribution`. Bind `clojure.test/*report-counters*` to `(ref clojure.test/*initial-report-counters*)` to capture the assertion counts.

The regression exercises `rsi evidence` and the daily cycle with two 24-hour windows and five tools (one usage event per tool per window, one missing receipt). The baseline reported three signatures resolved, two incorrectly (wrong session and wrong outcome), and one not measured; the regression failed five assertions with no errors. The candidate reports one genuine resolution and three unmeasured signatures; two of five tools have matched coverage in both windows. The focused suite passed 10 tests and 89 assertions.
