# ADR 0165 — Rerun failing tests in the live REPL (v1.163.0)

**Decision:** Add failure-directed reruns to `repl_eval`'s `test` action. Reuse the returned `:test/rerun` arguments with the same workspace and session. This is one substantial workflow feature: a failed namespace or cohort run now gives the agent a structured, executable next step without parsing human output, reselecting tests, or restarting the runtime. A single-var run retains its original execution mode. Reruns are explicit, never automatic.

## Comparison

Web search returned HTTP 429 after retry; bounded unauthenticated direct reads supplied the comparison. The claims below are limited to the checked docs.

| Workflow | Checked evidence | Tradeoff |
| --- | --- | --- |
| [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Documents Bash tool execution, with Codex shell commands surfaced in the TUI. | General command execution and visibility; the cited material doesn't describe a Clojure-var rerun contract. |
| [OpenCode tools](https://opencode.ai/docs/tools/) and [README](https://raw.githubusercontent.com/anomalyco/opencode/dev/README.md) | Document built-in shell commands and development tooling. | Broad tool coverage; the cited material doesn't describe failure attribution inside a persistent Clojure runtime. |
| Theseus before (do nothing) | Live tests return aggregate counts and normal output. | No extra bookkeeping, but users or agents must interpret output or rerun the original selector. |
| Theseus after | Live tests return bounded var attribution and, when complete, executable arguments. | Clojure-specific and requires a compatible `clojure.test` reporter; reporting remains synchronous and uses the existing test run. |

## Implementation and limits

Capture `:fail` and `:error` at the shared `clojure.test/report` seam for single-var, cohort and namespace runs. Delegate each event to the original reporter and keep existing summary and output. Keep up to 32 unique qualified names. Don't offer a rerun if a failure is unattributed, the list is clipped, the event counts disagree with the summary, or the names aren't valid within the original selection. Preserve explicit `:reload? false` across both string and keyword tool arguments. Cohorts still share fixtures on replay, but omitting green tests can change behaviors that rely on test order or shared state; the full selection remains the authority for verification. No parsing of stack traces, automatic retries, cross-namespace scheduling, durable history, or changes to fixture semantics. The capture adds bounded work per failure event and no network round trips; wall-clock latency was not benchmarked. The fixture-only failure control guards against suggesting a misleading narrower rerun.

## Release receipt

- **RDD — Failure-directed live test reruns.** Persistent `repl_eval` probe via `bb-agent.repl/run-repl-tool!`: define `user/a` with two failing assertions, `user/b` throwing `ex-info`, and green `user/green`; invoke `{:action "test" :var "user/a"}`, `{:action "test" :vars ["user/a" "green" "b"]}`, and `{:action "test" :ns "user"}` in the same workspace and session. Executable selectors: **0/3 → 3/3** red runs. Replaying the returned arguments preserved all fail/error counts (2/0, 2/1, 2/1); cohort and namespace replays ran **2 instead of 3** vars. Green control offered **0/1** reruns; an outside-var fixture failure withheld the rerun. Keyword/string/omitted reload probe on single-var rerun changed `[true false true]` to `[false false true]`.
- **Regression ratchet:** `bb-agent.v1109-full-rdd-test/live-test-results-rerun-only-attributed-failures` in the existing suite. In fresh processes, load checkout HEAD versions one at a time with `(load-file baseline)` before `(clojure.test/test-vars [#'bb-agent.v1109-full-rdd-test/live-test-results-rerun-only-attributed-failures])`: `repl_ops.clj` baseline exit 1 (11 failures, no attribution/rerun); `repl.clj` baseline exit 1 (3 failures, keyword `false` lost). Candidate focused suites `bb-agent.v1109-full-rdd-test` and `bb-agent.v1110-rdd-bottlenecks-test`: exit 0, **9 tests / 100 assertions**, zero failures/errors.
- Host `heal` dry-run and doctor exited 0; runtime health OK with 0 pending/dead outbox items. The retired-goal audit warning is reproducible in the existing synthetic `goal-health-graveyard-audit-and-doctor-test`; this did not reproduce a live service failure. The specific historical watcher reports and the one pending Telegram turn were not independently inspected. No confirmed live override.

### Reproduction commands

For each process use a fresh disposable directory `d`, export `HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" TMPDIR="$d"`, and use `bb -cp src:test:resources`. The REPL seam does not accept an outbox root and performs no external sends. For a baseline run, copy just the corresponding source with `git show HEAD:src/bb_agent/repl_ops.clj > "$d/baseline.clj"` (or `repl.clj`) and set `BASELINE="$d/baseline.clj"`.

```clojure
;; bb -cp src:test:resources -e '<form>'
(do
  (System/setProperty "java.io.tmpdir" (System/getenv "TMPDIR"))
  (require 'bb-agent.v1109-full-rdd-test 'bb-agent.v1110-rdd-bottlenecks-test)
  (let [summary (if-let [baseline (System/getenv "BASELINE")]
                  (let [c (ref clojure.test/*initial-report-counters*)]
                    (load-file baseline)
                    (binding [clojure.test/*report-counters* c]
                      (clojure.test/test-vars
                        [(resolve 'bb-agent.v1109-full-rdd-test/live-test-results-rerun-only-attributed-failures)]))
                    @c)
                  (clojure.test/run-tests 'bb-agent.v1109-full-rdd-test
                                          'bb-agent.v1110-rdd-bottlenecks-test))]
    (System/exit (if (and (pos? (:test summary)) (clojure.test/successful? summary)) 0 1))))
```
