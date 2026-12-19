# ADR 0183 — Follow exact RSI failure signatures across days (v1.181.0)

## Decision

Extend `bb rsi evidence <activation-time-ISO-8601> --days <1-7>` with a signature timeline; add optional `--signature <exact-key>` to show just one timeline. This is one substantial workflow improvement: an operator can now answer whether the *same failure* returned after an apparent recovery, with the affected tool's exposure next to each observation. Previously, that required joining separate pair classifications by hand; aggregate tool rates cannot answer it when the mix of failures changes.

| Option | Feature | Utility and cost here |
| --- | --- | --- |
| [OpenCrabs decision-cache ADR](https://github.com/opencrabs/opencrabs/blob/fcc8322c60bc94a83f90e0f350cbabda21e00ca7/src/docs/reference/DECISIONS.md) | Shadow mode counts would-hits without replacing model calls; promotion is separate. | Borrow the separation of evidence from action. A recurrence is for operator review, not a trigger. |
| [Promptfoo README](https://github.com/promptfoo/promptfoo/blob/c31dbb1234b99f200db072172df069830c303b6d/README.md) | Automated evaluations and side-by-side model comparisons. | Borrow the comparison view, but use recorded calls rather than spending new model calls or replaying prompts. |
| Do nothing | Keep per-pair signatures and tool-level rollups from ADR 0179. | No additional output or computation, but operators must reconcile identities, missing coverage and exposure manually. |
| Theseus signature follow-through | Exact-key after-window timeline, call denominators, coverage reasons and return days; optionally select one key. | One read-only aggregation over existing windows; no new dependency, state, remote calls or hot-path changes. |

The saved research step also checked the [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) for live workspace benchmark reporting and the Promptfoo README for repeatable comparisons; the pinned decision-cache ADR above adds the precedent for keeping measurement separate from intervention. We recommend keeping the read-only comparison on the active RSI CLI and leaving single-window and tool rollup semantics unchanged. A return requires a covered sighting, a later covered zero and a later covered sighting. Pending pairs, gaps, mismatched receipts and no tool exposure cannot supply a zero. A first sighting is not a return. A missing exact key says `:not-in-sample`, not “fixed.” Small denominators, changing task mix and signature drift can still mislead; this is not causal evidence. The full report grows with signature count times up to seven days; the focus option trims output, not disk reads or computation. No alert, rollout gate, state files, fuzzy matching, automated proposals, or inferred causal score.

## Release receipt

**RSI — Follow an exact failure signature across matched days, with call counts and explicit gaps.** Persistent nREPL, fixed activation `2026-01-02T12:00:00Z`, five requested pairs (four complete): synthetic shell calls at 13:00 UTC from Dec 30 through Jan 4, with only Jan 1 and Jan 3 carrying `shell:old`. The previous report showed a resolved/new pair separately and surfaced **0/1 explicit returns**. The candidate surfaces **1/1** on day 2 after **0/1 calls** on day 1 and **1/1** on day 2, with day 4 unmeasured and day 5 pending. Dispatch `rsi evidence 2026-01-02T12:00:00Z --days 5 --signature shell:old` through `bb-agent.cli/-main`: **usage exit 2 → report**, **391 vs 6,446 characters** for focused vs full candidate EDN (excluding trailing newline); an absent exact key reports `:not-in-sample`.

**Ratchet:** `bb-agent.rsi-empirical-test/activation-series-follows-exact-signatures` uses a real disposable ledger and fixed clock at `2026-01-05T12:00:00Z` to exercise the CLI with four requested pairs: **3 complete, 1 pending**, coverage mismatch distinguished from missing exposure, **0/2 → 1/2** for the returning signature, and no return for the first-seen signature. The identical test in an archive of `61dd0ba97ea8a65b3dcdf53aae21e27ef45b66ad` exited **1** (**6 failures / 7 assertions**, no errors): no timeline or return and CLI usage status 2. Candidate focused suite exited **0** (**12 tests / 113 assertions**, no failures or errors).

Run the candidate from the checkout:

```sh
h=$(mktemp -d "$PWD/.rsi-test.XXXXXX")
trap 'rm -rf "$h"' EXIT
export HOME="$h" THESEUS_HOME="$h" USERPROFILE="$h" TMPDIR="$h"
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.rsi-empirical-test)) (System/exit (if (t/successful? (t/run-tests (quote bb-agent.rsi-empirical-test))) 0 1))'
```

To isolate the baseline, extract `git archive 61dd0ba97ea8a65b3dcdf53aae21e27ef45b66ad` into a temporary tree, copy only the candidate `test/bb_agent/rsi_empirical_test.clj` into that tree, `cd` there and export fresh disposable home variables as above. Run:

```sh
bb -e '(require (quote bb-agent.rsi-empirical-test)) (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)] (clojure.test/test-vars [(var bb-agent.rsi-empirical-test/activation-series-follows-exact-signatures)]) (let [r @clojure.test/*report-counters*] (prn r) (System/exit (if (clojure.test/successful? r) 0 1))))'
```

**Live friction:** Host dry-run heal found nothing to repair. Doctor exited 0; runtime was healthy, with zero pending or dead outbox messages and one pending Telegram turn. The disposable `goal-health-graveyard-audit-and-doctor-test` exercised the goal-workspace warning class; the host counts and watcher incidents were not independently verified without live state. A single pending turn is not a confirmed regression. No override or live changes.
