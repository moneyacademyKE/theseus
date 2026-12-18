# ADR 0179 — Compare RSI activation across matched days (v1.177.0)

## Decision

Add `bb rsi evidence <activation-ISO-8601> --days <1-7>`. This is one substantial RSI capability: an operator can check whether a signal repeats or reverses after activation without stitching together exports or comparing days that straddle the wrong boundary. The existing no-flag report is unchanged.

Pair 1 compares the 24 hours immediately before and after activation. Pair N steps outward N−1 days on both sides, producing disjoint half-open windows of equal length. An after window must finish before or at the report clock; otherwise its pair is pending with an explicit `:ready-at`. Each completed pair includes the existing failure signature, call denominators and receipt coverage comparisons. Per-tool tallies count days by direction, leaving unmeasured days and pending pairs separate. A completed day is not necessarily measured for any given tool; a tool never seen in completed pairs does not get a synthetic row. This is observational evidence, not proof of a fix or of receipt attribution.

## Comparison and tradeoffs

| Option | Checked feature | Utility and cost here |
| --- | --- | --- |
| [OpenCrabs decision-cache ADR](https://github.com/opencrabs/opencrabs/blob/fcc8322c60bc94a83f90e0f350cbabda21e00ca7/src/docs/reference/DECISIONS.md) | Shadow mode still calls the model, counts would-hits, and leaves promotion to the operator. | Adopt the separation between measurement and intervention; no cache, promotion, or rollout logic. |
| [Promptfoo README](https://github.com/promptfoo/promptfoo/blob/c31dbb1234b99f200db072172df069830c303b6d/README.md) | Automated evaluations and side-by-side model comparisons. | Adopt the side-by-side view; use recorded tool exposure instead of rerunning prompts or adding a provider or evaluator. |
| Do nothing | One adjacent matched pair. | No additional code or runtime cost, but it cannot show a reversal on the next matched day. |
| Theseus series (recommended) | Bounded, disjoint day comparisons and exposure-aware direction counts. | Reuses the existing evidence path and indexes observations once per report. Up to 14 window digests instead of two; no model call, write, or hot-path latency. |

Small samples, changing task mix, retention, and receipt gaps can produce misleading trends. Treat direction counts as triage, not confidence or causality; inspect the individual denominators and coverage. Deliberately not built: pooled scores, significance claims, a rollout gate, automatic proposals, or new durable state.

## Release receipt

**Persistent nREPL / active CLI:** The fixture in `bb-agent.rsi-empirical-test/activation-series-shows-repeatability-and-missing-exposure` seeds usage and receipts around `2026-01-02T12:00:00Z`. Dispatch `rsi evidence 2026-01-02T12:00:00Z --days 4` through `bb-agent.cli/-main` with a fixed clock of `2026-01-05T12:00:00Z`. The original dispatcher rejects the flag (exit **2**, **0/4** requested pairs returned); the legacy no-flag report can only show the adjacent pair. The candidate returns **3/4 complete, 1/4 pending**. For shell, pair 1 improves from **1/2 to 0/2 failures**; pair 2 reverses from **0/1 to 1/2**. Pair 3 has no shell comparison, and pair 4 is pending until `2026-01-06T12:00:00Z`. The rollup reports **1 improved, 1 regressed, 1 unmeasured, 1 pending**. The bare task also exits **0** with `--days 2` in an empty disposable home, returning two completed calendar pairs without inventing tool exposure.

**Ratchet:** `activation-series-shows-repeatability-and-missing-exposure` covers the reversal, midnight-independent boundaries, missing exposure, readiness, read-only operation, and six invalid flag inputs. This is a new mode, not a bug fix. Run from the checkout with disposable homes:

```sh
root=$(mktemp -d "$PWD/.rsi-test.XXXXXX")
trap 'rm -rf "$root"' EXIT
export THESEUS_HOME="$root" HOME="$root" USERPROFILE="$root" TMPDIR="$root"
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.rsi-empirical-test)) (System/exit (if (t/successful? (t/run-tests (quote bb-agent.rsi-empirical-test))) 0 1))'
```

Exit **0**, **11 tests / 103 assertions**. To reproduce the old exit, save `git show HEAD:src/bb_agent/cli.clj` to `$root/cli.clj` from the unstamped candidate, load that file with `bb -e`, then call the same `bb-agent.cli/-main` with the four-day argument. `bb lint`, `bb test-roster`, and `bb anti-slop src/bb_agent/cli.clj src/bb_agent/rsi.clj src/bb_agent/rsi_evidence.clj test/bb_agent/rsi_empirical_test.clj` also exited **0**.

**Live friction:** The host's heal dry-run found nothing to repair; doctor exited 0 and the runtime receipt showed healthy, with no outbox or pending turns. The doctor goal-workspace warning class was reproduced via `goal-health-graveyard-audit-and-doctor-test` in a disposable workspace. It is not evidence of a current runtime failure; the exact counts and old watcher incidents were not independently verified without live state. No pillar override.
