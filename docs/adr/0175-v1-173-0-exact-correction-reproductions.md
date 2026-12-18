# ADR 0175 — Exact correction reproductions (`v1.173.0`)

## Decision

Let operators pin *why* a baseline reproduction must fail in `bb eval correction-cohort`. ADR 0171's cohort gate accepted any failure on the baseline side of a reproduction as long as the candidate and controls passed. For a fixture that requires `read_file` and disallows `shell`, a run that used both could therefore stand in for a run that never read the file. A candidate that passes both does not establish that the submitted baseline exercised the correction under review.

This is one substantial RSI feature: an operator can now build a review gate backed by a specific failure signature, not just a red-to-green transition. The same command reports the expected and observed signatures and the matched denominator. The report and input validation support that one capability; they are not separate release outcomes.

## Comparison

| Approach | Checked behavior | Complexity versus utility |
| --- | --- | --- |
| [OpenCrabs README, Debug Logging](https://github.com/opencrabs/opencrabs/blob/4e857198bf0d1e6e2e1db40ede049dd4a3f91ec3/README.md#debug-logging) | Structured debug logs can be enabled via CLI or a hot-reloadable config toggle. | Useful for discovering how a run failed; this documented surface collects evidence rather than adjudicating matched replays. No new logging needed for this feature. |
| [Promptfoo Test Case Configuration](https://github.com/promptfoo/promptfoo/blob/77f786a10bcf2dbd7227bf4b753fb4badfbf4e4a/site/docs/configuration/test-cases.md) | Evaluation scenarios compose test data, variables, and assertions; CSV can carry assertions. | Flexible assertion-driven evaluation; Theseus needs only an exact gate on existing local tool traces, not a general assertion language or test-data importer. |
| Do nothing (ADR 0171) | Baseline expectations are `:pass` or `:fail`; candidates must all pass. | No manifest changes, but wrong and mixed failure causes can count toward review. |
| Exact signature (recommended) | On a `:fail` row, optionally pin the nonempty set of fixture violations and require an exact match. | Explicit author intent and bounded comparison; old manifests still work, but their failures remain coarse. |

## Operator workflow and bounds

For an existing fixture requiring `read_file` and forbidding `shell`, add this field to the relevant failing baseline row:

```edn
{:id "repro" :expect-before :fail
 :expect-failures [[:missing-required "read_file"]]
 :before "r0.edn" :after "r1.edn"}
```

Use `[:used-forbidden "shell"]` for a forbidden tool invocation; include both entries when both are part of the intended signature. Order does not matter. The manifest validator rejects empty lists, duplicate entries, violations not declared by the fixture, and signatures on passing controls (exit 2). An extra or missing baseline violation produces `baseline-mismatch` (exit 1), even when every candidate passes. Unpinned rows retain the ADR 0171 contract. This matches tool-rule failures, not root cause in the stronger sense: two traces with the same tool violations can still differ in intent or context. An incidental extra violation can also reject a true reproduction; the report exposes that difference rather than silently counting it. Operators should check the evidence before changing the pin.

The highest seam that still knows the expected signature is cohort baseline matching. Both required-tool and forbidden-tool assertions use the shared tool-failure extraction. Single-pair `eval correction` and general assertion suites still report their existing verdicts; neither has a row-level signature contract. No generic rule DSL, trace collection, new dependencies, provider calls, state files, or automatic promotion. Local work remains bounded by the existing 2–16 pairs and input size limits, with one tool-name set per trace and sorted diagnostics only for pinned rows. No extra reads or network latency; wall time was not benchmarked. Reports do not echo trajectory args, outputs, or metadata.

## Evidence

Persistent Babashka nREPL established the CLI baseline before edits and replayed `bb eval correction-cohort rule.edn pairs.edn` after. Each invocation used one reproduction and one passing control. Fixture: `{:id "reader" :assertions {:required-tools ["read_file"] :forbidden-tools ["shell"]}}`. `pairs.edn` contains the reproduction above and `{:id "control" :expect-before :pass :before "c0.edn" :after "c1.edn"}`. Input trajectories use `{:steps [{:tool "read_file"}]}` for `r1.edn`, `c0.edn`, and `c1.edn`; vary only `r0.edn`'s tool vector. Run once without the `:expect-failures` key and once with it for each row below. All probes used synthetic data in disposable homes; the command has no outbox path or sends.

| `r0.edn` tool names | v1.172.0 unpinned | v1.172.0 pinned | Candidate unpinned | Candidate pinned |
| --- | --- | --- | --- | --- |
| `[]` | exit 0, 2/2 matched | exit 2, unsupported | exit 0, 2/2 matched | exit 0, 2/2 matched |
| `["read_file" "shell"]` | exit 0, 2/2 matched | exit 2, unsupported | exit 0, 2/2 matched | exit 1, 1/2 matched |
| `["shell"]` | exit 0, 2/2 matched | exit 2, unsupported | exit 0, 2/2 matched | exit 1, 1/2 matched |

With a pin, the gate admits 1/1 intended reproduction and 0/2 distractors (previous supported gate: 1/1 and 2/2). The control and candidates held constant: before 1/2 passing and after 2/2 passing in every scored run. These are adversarial fixtures, not an estimate of field prevalence.

### Regression ratchet

`correction-cohort-pins-the-baseline-failure-signature` exercises the CLI and asserts the exact outcomes, bounded report, and rejection of four malformed pins. For the isolated baseline run, archive checkout base `27cdd94` into a disposable directory and copy in only `test/bb_agent/correction_eval_test.clj` from the candidate. Run this command from that archived root and again from the candidate root, with fresh disposable `HOME`, `USERPROFILE`, `THESEUS_HOME`, and `TMPDIR`:

```sh
bb -cp src:test:resources -e '
(require (quote bb-agent.correction-eval-test))
(binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
  (clojure.test/test-var
    (resolve (quote bb-agent.correction-eval-test/correction-cohort-pins-the-baseline-failure-signature)))
  (prn @clojure.test/*report-counters*)
  (System/exit (if (clojure.test/successful? @clojure.test/*report-counters*) 0 1)))'
```

Baseline exit 1: 11 passes, 15 failures, 0 errors; pinned manifests returned exit 2 rather than distinguishing the intended and mismatched exposures. Candidate exit 0: all 26 assertions passed. The existing `bb test:operator-surfaces` gate passed 8 tests / 85 assertions; a direct `clojure.test/run-tests` of `bb-agent.correction-eval-test` and `bb-agent.eval-harness-test` passed 8 tests / 82 assertions. Scoped lint and anti-slop passed.

### Host health context

The runner reported heal and doctor exit 0, a healthy active runtime (`v1.153.0`), and zero pending/dead outbox items or pending turns. In a disposable nREPL home the dry-run diagnostic found and retained both synthetic stale locks. A synthetic retired goal workspace reproduced the missing-git, watcher-crash, and split-halt warning shapes. This shows why those warnings can appear without an active-path failure; it does not establish the origin or age of the host's entries. No live logs or paths were probed, no confirmed active defect justified an override, and neither warning was changed by this release.
