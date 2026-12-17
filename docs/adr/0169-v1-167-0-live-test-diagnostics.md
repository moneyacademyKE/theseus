# ADR 0169 — Live test diagnostics (`v1.167.0`)

## Decision

Make `repl_eval` with `action: test` an actionable diagnostic workflow in a persistent Babashka session. A noisy setup or fixture no longer eats the verdict; the same response gives exact counts, up to four structured assertion/exception previews, and existing focused rerun arguments when attribution is complete. Users can go from a noisy namespace run to the relevant assertion and rerun without leaving the session or scanning its log. This is **one substantial RDD feature**, not a bundle of separate fixes.

Example: `{"action":"test","vars":["my.tests/regression","control"],"reload?":false}`. Read `test/summary`, then `test/diagnostics` for the var, nested context, message, expected/actual, and line when supplied by `clojure.test`. `test/diagnostics-truncated?` signals omitted events; `test/failures-complete?` describes var attribution, a separate limit. Use `test/rerun` as the next test call when present. A transport result without readable counts is an error, not a pass.

## Alternatives and tradeoffs

| Checked primary source | Feedback model | Decision for Theseus |
| --- | --- | --- |
| [OpenCrabs README](https://github.com/opencrabs/opencrabs/blob/main/README.md), Persistent Storage and Full Terminal Access | Records tool executions including bash and documents shell-output optimization and persistent input history. | Keep bounded output for context cost, but don't let text reduction decide a test's verdict. |
| [OpenCode tools](https://opencode.ai/docs/tools/), Bash | Gives agents a general shell-command tool. | Shell remains useful for full runs, but a shell transcript is not a substitute for diagnostic data from the live Babashka test context. |
| [CIDER running tests](https://github.com/clojure-emacs/cider/blob/master/doc/modules/ROOT/pages/testing/running_tests.adoc) | Runs tests in the REPL; reports failures and offers optional fail-fast. | Use the same live feedback principle without an editor integration or changing which tests run. |
| Do nothing | No implementation cost; ordinary small transcripts still work. | Rejected: a clipped `:value` can look green and drop both counts and the next action. |

The defect was local to this checkout, not a verified live override. Host heal exited 0 with every repair count zero; doctor exited 0; runtime on `v1.153.0` reported healthy with zero pending/dead outbox and zero pending turns. Doctor's goal-workspace warning (`missing-git=17`, `watcher-crashes=2`, `split-halt=1`) was noisy: a disposable archived-workspace fixture with a watcher error file and a halt bundle produced the same three categories (1 each) without establishing an active failure. The current status or cause of the host workspaces cannot be inferred from that aggregate; no live logs or state were inspected.

Siblings: single-var (`:var`), fixture-aware grouped vars (`:vars`), and namespace runs (`:ns`, including `:file` resolution) all previously serialized the transcript inside the verdict at the `repl-ops/run-test!` seam. Stream text on nREPL stdout instead, retain bounded data in the verdict, and require nonnegative counts before classifying it. Reusing the existing report binding costs no extra evaluations, subprocesses, dependencies, or persistent files. Capturing previews adds rendering work for the first four failures and attribution work for a bounded prefix. Exact counts are never inferred from previews. Unprintable fields fall back to a placeholder; incomplete attribution withholds the shortcut rather than suggesting an incomplete rerun. The deliberate cost is conservative truncation of long previews/attribution and reporting an unreadable verdict as an error even if the underlying test may have passed. No measured live latency claim; this adds no round trips. No fail-fast mode, report storage, UI, or transport-wide redesign was built.

## Verification receipt

Persistent nREPL baseline and replay called `bb-agent.repl/run-repl-tool!` with a disposable `:cwd`, fixed `:session/id`, and `:reload? false`. An eval defined three `user` tests that print 20,000 characters before passing, failing with nested `testing`, or throwing an `ex-info`. Run `{:action "test"}` merged with each of `{:var "user/green"}`, `{:var "user/mismatch"}`, `{:var "user/throws"}`, `{:vars ["user/mismatch" "green" "throws"]}`, and `{:ns "user"}`. The exact names and fixture forms are in `live-test-diagnostics-survive-noisy-output`, which exercises the actual `repl_eval` dispatch. Readable correct verdicts **0/5 → 5/5**; false greens **4/4 → 0/4** on failing runs; rerun arguments **0/4 → 4/4**; structured assertion/exception examples **0/2 → 2/2**. A seven-failure test with 500 NUL characters per message preserves all seven failures, returns four previews and reports omitted events. In the long-ID namespace case, 32 additional failures with 550-character name suffixes preserve counts and withhold a partial rerun.

### Reproduce the regression ratchet

Run in this checkout with Babashka and a disposable test home; the selected test passes an explicit temporary `:outbox-root`. No provider or external sends. The baseline snapshot is this checkout's `01532a3` with only the final regression test file copied in (not the production fix).

```sh
set -eu
t=$(mktemp -d "$PWD/.rdd-gate.XXXXXX")
trap 'rm -rf "$t"' EXIT
mkdir "$t/home" "$t/state" "$t/tmp" "$t/base"
git archive 01532a3 | tar -xf - -C "$t/base"
cp test/bb_agent/v1110_rdd_bottlenecks_test.clj "$t/base/test/bb_agent/"
export HOME="$t/home" USERPROFILE="$t/home" THESEUS_HOME="$t/state" TMPDIR="$t/tmp"
probe='(require (quote bb-agent.v1110-rdd-bottlenecks-test))
(let [v (resolve (quote bb-agent.v1110-rdd-bottlenecks-test/live-test-diagnostics-survive-noisy-output))
      r (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
          (clojure.test/test-vars [v]) @clojure.test/*report-counters*)]
  (binding [*out* *err*] (clojure.test/report (assoc r :type :summary)))
  (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
baseline=0
(cd "$t/base" && bb -cp src:test -e "$probe") || baseline=$?
test "$baseline" = 1
bb -cp src:test -e "$probe"
bb -cp src:test -e '(require (quote bb-agent.v1109-full-rdd-test) (quote bb-agent.v1110-rdd-bottlenecks-test))
(let [r (clojure.test/run-tests (quote bb-agent.v1109-full-rdd-test) (quote bb-agent.v1110-rdd-bottlenecks-test))]
  (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
```

`live-test-diagnostics-survive-noisy-output`: baseline exit 1 (10/32 assertions passed, 22 failures, 0 errors; noisy failures returned `:ok` with unreadable/missing counts); candidate exit 0 (32/32, 0 failures, 0 errors). Both registered focused suites: exit 0, 10 tests, 132 assertions, zero failures/errors.
