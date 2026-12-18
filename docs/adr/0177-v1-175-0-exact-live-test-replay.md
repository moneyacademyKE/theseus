# ADR 0177 — v1.175.0: Replay an exact live test selection

**Status:** Accepted for the v1.175.0 candidate · **Pillar:** RDD

## Context

The live test verdict and scoped journal show counts and, when available, a failure-only `:test/rerun` selector. Neither could replay the original experiment: the failed subset omits passing controls, a passing run has no failure selector, and a later test can make “rerun last” ambiguous. This is an RDD gap, not a verified production incident. The host supplied successful heal and doctor exits, healthy runtime, and empty outbox and pending-turn counts. The doctor goal-health warning (41 workspaces; missing Git, watcher crashes, split halt) concerns a different seam. The disposable `bb-agent.goal-autopsy-preventions-test/goal-health-graveyard-audit-and-doctor-test` reproduced the synthetic audit shape (1 test, 7 passing assertions, exit 0); it did not verify the host's workspace counts or their cause. No live state was consulted and no pillar override applies.

## Comparison and decision

| Primary source checked | Mechanism | What carries over |
| --- | --- | --- |
| [OpenCrabs README, `main`, Bang Operator](https://github.com/opencrabs/opencrabs/blob/main/README.md#L664) | `!cmd` puts direct shell feedback in the conversation and working-directory context that produced it. | Keep feedback where it was produced. The documented shell feedback mechanism does not describe replaying an exact Clojure test selection. |
| [CIDER failure rerun](https://github.com/clojure-emacs/cider/blob/master/lisp/cider-test.el#L1111) and [last-test rerun](https://github.com/clojure-emacs/cider/blob/master/lisp/cider-test.el#L1231) | Separate commands for rerunning the last test and rerunning failed/erring tests. | Keep exact repetition separate from failure triage; use an ID rather than last-run state so a later probe cannot change the target. |
| Theseus before this release | Journal counts and failure-only arguments, or manual reconstruction. | Doing nothing adds no storage or lookup cost, but makes controlled retests depend on recovering the original input from the conversation. |
| Theseus candidate | `repl_eval` test verdicts and scoped test history expose `:test/run-id`; `test` with `run-id` repeats the recorded selector and reload mode. | One extra field to copy; no retyping or accidental substitution of the failure subset for the control group. |

**Recommendation:** reuse the existing bounded journal, not a new replay store. After a verdict, call `repl_eval` with `{"action":"test","run-id":"<test/run-id>"}` in the same workspace and session. Use `{"action":"history","kind":"test"}` to find an older ID. Pass `cwd` as usual if needed. The original run may be passing or failing; the replay receives a fresh verdict and ID. The shared test runner records the normalized namespace, single var, or ordered same-namespace var selection plus reload mode; a file selector is resolved to its namespace when the original test runs. The history lookup checks both workspace and session. Missing, evicted, legacy, or foreign IDs do not start a test. IDs cannot be combined with replacement selectors or a reload override. Failure-only `:test/rerun` remains independent.

This is one substantial workflow capability rather than a bundle: a developer can recover and rerun a specific live experiment, including its passing controls, after intervening tests without rebuilding the invocation. Doing that by copying a selector works only when the selector is still available. A single recent-run shortcut would be simpler but could silently select the wrong experiment. A separate index, migration or snapshot of source/REPL state would add durability and lifecycle complexity without helping the common edit-and-retest loop; none was built. Replay uses **current code and live state**, not a snapshot or a guarantee of identical results. Explicit IDs and scope checks reduce false matches; old rows lack IDs and new IDs expire with journal retention. Lookup adds one bounded local journal read and scan before the usual live test; there is no remote call or added test execution beyond what was requested. Latency was not benchmarked.

## Release evidence

**Exact live test replay.** Persistent `repl_eval` baseline and replay: in an isolated workspace/session, eval `(require '[clojure.test :as t]) (t/deftest z-failure (t/is false)) (t/deftest a-control (t/is true))`. Run `{"action":"test","vars":["user/z-failure","user/a-control"],"reload?":false}`, then the passing probe `{"action":"test","var":"user/a-control","reload?":false}`. Fetch `{"action":"history","kind":"test"}` and issue `{"action":"test","run-id":"<first verdict ID>"}` (use an unknown UUID when baseline has no ID). Baseline: original 2 tests (1 pass, 1 fail), intervening 1 pass, 0/2 identified history rows, 0/2 tests replayed. Candidate: same original and intervening verdicts, 2/2 identified history rows, exact replay 2/2 (1 pass, 1 fail, 0 errors), and a different session executes 0 tests with that ID.

Regression ratchet: `bb-agent.rdd-journal-test/retained-test-run-replays-exact-selection`; run `clojure.test/test-vars` on that var with `bb -cp "$CP" -e`, using separate disposable homes. For the baseline, prepend a directory populated with `git show cfb34465855bac0087a5d9055acb03d98ea9a7ea:src/bb_agent/<file>.clj` for `repl`, `repl_ops`, and `tools` to the candidate `src:test:resources` classpath, while retaining the same candidate test. Baseline exited 1 (1 test, 15 passes, 6 failures: absent IDs/selection and no replay); candidate exited 0 (1 test, 21 passes, no failures or errors). Focused `clojure.test/run-tests` for `bb-agent.rdd-journal-test`, `bb-agent.v1109-full-rdd-test`, and `bb-agent.repl-test`: exit 0, 19 tests / 179 assertions, zero failures or errors. Commands below capture the exit behavior. The focused run also logged a recovered `path-lock/release-path-lock` `NoSuchFieldException`; it did not fail an assertion or prevent replay. Its production impact was not verified. All runs used disposable `HOME`, `USERPROFILE`, and `THESEUS_HOME`; no outbox-accepting path or external send is exercised.

```sh
repo=$PWD
scratch=$(mktemp -d "$repo/.replay-check.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
mkdir -p "$scratch/baseline/bb_agent"
for f in repl repl_ops tools; do
  git show "cfb34465855bac0087a5d9055acb03d98ea9a7ea:src/bb_agent/$f.clj" \
    > "$scratch/baseline/bb_agent/$f.clj"
done
for mode in baseline candidate; do
  box="$scratch/$mode-home"
  mkdir "$box"
  cp="$repo/src:$repo/test:$repo/resources"
  if [ "$mode" = baseline ]; then cp="$scratch/baseline:$cp"; fi
  result=0
  (cd "$box"; export HOME="$box" USERPROFILE="$box" THESEUS_HOME="$box" TMPDIR="$box"
   bb -cp "$cp" -e '
     (System/setProperty "java.io.tmpdir" (System/getenv "TMPDIR"))
     (require (quote bb-agent.rdd-journal-test))
     (let [r (ref clojure.test/*initial-report-counters*)]
       (binding [clojure.test/*report-counters* r]
         (clojure.test/test-vars
           [(resolve (quote bb-agent.rdd-journal-test/retained-test-run-replays-exact-selection))]))
       (prn @r)
       (System/exit (if (and (= 1 (:test @r)) (clojure.test/successful? @r)) 0 1)))') || result=$?
  printf '%s exit=%s\n' "$mode" "$result"
  if [ "$mode" = baseline ]; then test "$result" = 1 || exit 1; else test "$result" = 0 || exit 1; fi
done
box="$scratch/focused-home"
mkdir "$box"
HOME="$box" USERPROFILE="$box" THESEUS_HOME="$box" TMPDIR="$box" bb -cp src:test -e '
  (System/setProperty "java.io.tmpdir" (System/getenv "TMPDIR"))
  (let [suites (quote [bb-agent.rdd-journal-test bb-agent.v1109-full-rdd-test bb-agent.repl-test])]
    (apply require suites)
    (System/exit (if (clojure.test/successful? (apply clojure.test/run-tests suites)) 0 1)))'
```
