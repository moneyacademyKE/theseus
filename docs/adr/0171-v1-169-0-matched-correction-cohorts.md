# ADR 0171 — Matched correction cohorts (v1.169.0)

## Decision

Add `bb eval correction-cohort` to the existing offline correction evaluator. One manifest applies one tool-choice assertion to 2–16 matched baseline/candidate pairs. Declare at least one expected baseline failure (reproduction) and one expected baseline pass (control). Review is supported only when all baseline expectations match and all candidates pass. The report includes the full denominator and one verdict per pair; it does not print trace bodies. See the [operator instructions below](#check-several-reproductions-and-controls-together).

This is one substantial RSI capability: an operator can go from one favorable example to a repeatable regression check with passing controls and an aggregate exit status. The old single-pair command cannot accept a preserved control as a positive result. No new dependency, durable state, model call, automatic rollout, or retired runner is involved.

## Check several reproductions and controls together

Write `pairs.edn` next to the traces. Keep each pair on the same task and comparable inputs. Declare the expected **baseline** result for each pair: `:fail` for a known reproduction and `:pass` for a control that the candidate must preserve.

```clojure
[{:id "repro-a" :expect-before :fail
  :before "repro-before.traj.edn" :after "repro-after.traj.edn"}
 {:id "control-a" :expect-before :pass
  :before "control-before.traj.edn" :after "control-after.traj.edn"}]
```

Run `bb eval correction-cohort fixture.edn pairs.edn`. Include 2–16 pairs with both baseline expectations represented. Pair IDs and trace filenames must be unique; traces must be `.edn` files beside the manifest, not paths to other directories or symlinks. Use neutral IDs because they appear in the report.

- **Exit 0 — `ready-for-review`:** all baselines match expectations and all candidates pass.
- **Exit 1 — `baseline-mismatch` or `candidate-failed`:** check the individual verdicts. An improved overall pass count does not excuse a failing control.
- **Exit 2 — invalid input:** no partial cohort report is emitted.

The report contains pair counts and verdicts, not trace contents. It cannot tell whether you picked representative or distinct runs; that remains part of review.

## Alternatives and evidence

| Approach | Checked behavior | Utility and cost |
| --- | --- | --- |
| [OpenCrabs](https://github.com/opencrabs/opencrabs/blob/4e857198bf0d1e6e2e1db40ede049dd4a3f91ec3/README.md#debug-logging) | Documents opt-in file debug logging and a panic record written even when debug is off. | Useful for finding an actual incident; does not give this workflow a matched correction verdict. Keep capture and evaluation separate rather than adding another logging stream. |
| [Promptfoo test cases](https://github.com/promptfoo/promptfoo/blob/77f786a10bcf2dbd7227bf4b753fb4badfbf4e4a/site/docs/configuration/test-cases.md) | Documents declarative cases with variables, assertions, and external test data. | Borrow the explicit case-list pattern; no provider, assertion language, or dependency is needed to evaluate recorded tool choices. |
| Do nothing: single-pair `bb eval correction` | One comparison, exit 0 only on fail → pass. | No implementation cost, but operators must reconcile multiple exits and cannot gate on a preserved control in one command. |
| Matched correction cohort | Same assertion semantics, explicit baseline expectations, combined verdict and counts. | One small manifest and more offline I/O than a single pair; supports repeatable review without ingesting or generating traces. |

Neutral IDs and sibling filenames are explicit and unique. This detects omitted control *classes* and mislabeled baselines, not cherry-picking, semantically mismatched runs, or duplicate content under different filenames. Tool presence is not task quality. A flaky or nonrepresentative control can block review; inspect the pair rather than treating a green aggregate as proof. Runtime cost is linear in the selected inputs (up to 32 traces, each capped at 8 MiB); there is no online latency, and a worst-case offline timing claim was not measured. Do not build automatic trace discovery, capture, artifact storage, statistical inference, or promotion here.

## Live triage

Host evidence: canonical `main` at `3be67f13`, no occupied paths; that HEAD is an ancestor of the supplied `d3eeb43` checkout. Heal dry-run and doctor exited 0; runtime reported healthy v1.153.0 with no pending/dead outbox entries or pending turns. The `:goal-health` audit warned about 41 workspaces (17 missing git, 2 watcher crashes, 1 split halt). In disposable nREPL, creating one empty `goals` child then calling `bb-agent.doctor/check-goal-health` returned `:warning`, with counts 1/0/0. This reproduced the missing-git warning class, not the host incidents; their timing and causes cannot be verified without live state. No confirmed active defect or evidence to classify the watcher/split-halt findings as transient; no pillar override. Search yielded no relevant matches; the comparison above uses directly checked primary docs.

## Release receipt

Persistent disposable nREPL baseline: `compare-correction` applied to each of three tool-only pairs gave two `:ready-for-review` verdicts and one `:candidate-failed`; preserved pass → pass was `:baseline-passed`, not an accepted control in the single-pair workflow. Before the edit, the cohort invocation had no report or joint verdict (exit 2, unknown command). Replayed through `bb-agent.eval-harness/-main` in nREPL-spawned Babashka and through the registered `bb eval correction-cohort fixture.edn pairs.edn` task in the test below. Fixture requires `read_file` and forbids `shell`; paired input is `[shell] → [read_file]`, `[search shell] → [search read_file]`, and control `[read_file] → [read_file]` unless varied as shown:

| Replay | Baseline expectations matched | Before → after passing pairs | Exit |
| --- | ---: | ---: | --- |
| Control preserved | 3/3 | 1/3 → 3/3 | 0 `ready-for-review` |
| Control candidate adds `shell` | 3/3 | 1/3 → 2/3 | 1 `candidate-failed` |
| First baseline already uses `read_file` | 2/3 | 2/3 → 3/3 | 1 `baseline-mismatch` |
| Omit control | Not evaluated | No partial report | 2 invalid input |

Registered ratchet: `correction-cohort-protects-controls-and-verifies-baselines`. Run in an isolated `git archive d3eeb43` with only the test file copied in, then in the candidate. Baseline exited 1 (12 failures, no errors; unknown cohort command exited 2 in place of exit 0 on the clean input); candidate exited 0 (23 assertions). Every process used disposable `HOME`, `USERPROFILE`, `THESEUS_HOME`, and temporary files; no outbox seam is used.

```sh
# With HOME, USERPROFILE, THESEUS_HOME and TMPDIR pointing at disposable dirs:
bb -cp src:test:resources -e '
(require (quote [clojure.test :as t]) (quote [bb-agent.correction-eval-test :as suite]))
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [#'"'"'suite/correction-cohort-protects-controls-and-verifies-baselines])
  (prn @t/*report-counters*)
  (System/exit (if (zero? (+ (:fail @t/*report-counters*) (:error @t/*report-counters*))) 0 1)))'

bb -cp src:test:resources -e '
(require (quote [clojure.test :as t]) (quote bb-agent.correction-eval-test) (quote bb-agent.eval-harness-test))
(System/exit (if (t/successful? (t/run-tests (quote bb-agent.correction-eval-test) (quote bb-agent.eval-harness-test))) 0 1))'
bb test:operator-surfaces
```

Focused pair: 7 tests / 56 assertions, exit 0. Registered operator surfaces: 7 tests / 59 assertions, exit 0. These are deterministic fixture measurements, not claims about live failure rates, certification, or a published binary.
