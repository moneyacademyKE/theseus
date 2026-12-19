# ADR 0185 — Compare retained REPL test runs (v1.183.0)

**Status:** Accepted · **Pillar:** RDD

## Context

The host reported healthy runtime on v1.180.0, zero queued turns or outbox work, and successful heal dry-run and doctor exits. One stale-lock finding and a legacy goal workspace warning accompanied those receipts. Disposable fixtures reproduced the warning shapes (old lock, missing git metadata, watcher crash text, split halt artifact); they do not identify the real lock's owner or establish a current runtime regression. No live paths were inspected and no live override is claimed. The focused suite also printed a recovered path-lock `NoSuchFieldException` diagnostic without failing; no causal link to the host warning was established.

Two focused REPL runs can have identical totals while a fix repairs one test and breaks another. Existing discovery, journal history, and exact replay make the runs easy to obtain but leave the per-var comparison to the caller. This release adds one substantial workflow: baseline → exact replay → classify the change without executing a third run. It is particularly useful when fixtures are costly or mutate local state.

## Comparison

| System | Evidence checked | Benefit and tradeoff for this workflow |
| --- | --- | --- |
| OpenCrabs | [Primary README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md), which lists saved chat sessions and tool executions | Retained execution context helps resume a task. A general tool history is broader than the matched clojure.test comparison needed here. |
| OpenCode | [CLI documentation](https://opencode.ai/docs/cli/), including session selection, resume, and replay | Session-aware replay is a useful model for obtaining the second observation. Conversation replay alone is not evidence that two focused test selections match. |
| Theseus | Existing `repl_eval` test, history, and exact run-ID replay | Typed selections and failure attribution let us compare directly with no new store or dependency. Only retained, attributable results qualify. |

## Decision and limits

Use `repl_eval` with `action: "compare-tests"`, `before-id`, and `after-id` from `test/run-id`. Start with an explicit `:vars` selection and obtain the second run with `action: "test"` and the first `run-id`. The result partitions the selection into recovered, newly failing, still passing, and still failing vars, with both aggregate summaries and the compared denominator. Order in each bucket follows the selection.

Doing nothing costs no code but leaves callers to make a manual join, and totals alone can hide regressions. The recommendation adds a bounded read of the existing scoped journal and a linear partition over at most 32 selected vars; no nREPL round trip or test execution is needed for comparison. No latency benchmark was run. To avoid false positives the comparison rejects foreign or missing records, mismatched ordered selections or reload modes, and older, skipped, or clipped runs without complete evidence. It reports observed outcomes, not which code change caused them; fixture conditions and flakes can still move a result. Deliberately not built: whole-namespace comparisons, cross-session joins, historical backfill, automatic retries, and a new store or UI.

## Release receipt

- **Compare matched live REPL test runs without reexecuting them.** In persistent `repl_eval`, use the setup string from `compare-retained-test-runs-without-reexecution`, run `{:action "test" :vars ["user/a" "b" "c" "d"] :reload? false}`, then evaluate `(reset! phase :after)` and replay the first ID with `{:action "test" :run-id before-id}`. Call `{:action "compare-tests" :before-id before-id :after-id after-id}`. Both runs reported 4 tests, 2 passing assertions, 2 failing assertions, and 0 errors. Baseline: `:error` (unknown action), 0/4 transitions reported; candidate: `:ok`, 4/4 reported (`a` recovered, `b` newly failing, `c` still passing, `d` still failing). The live probe counter stayed 26 → 26 during comparison; the isolated test starts at zero and stays at 8 after two runs and comparison.
- **Ratchet:** `compare-retained-test-runs-without-reexecution` in `bb-agent.v1110-rdd-bottlenecks-test`. With the same test copied into an isolated archive of checkout HEAD `abcb11d`, `clojure.test/test-vars` via `bb -cp src:test:resources -e` exited 1: 4/8 assertions failed because the action was absent, 0 errors. Candidate exited 0: 8/8 assertions passed, including rejection of foreign, reordered, and fixture-skipped runs. The four focused suites ran 27 tests, 259 assertions, 0 failures/errors, exit 0.

Run the single test using disposable `HOME`, `USERPROFILE`, `THESEUS_HOME`, and `TMPDIR`; the test passes its own temporary `:outbox-root`:

```sh
h=$(mktemp -d "$PWD/.rdd-test.XXXXXXXX")
trap 'rm -rf "$h"' EXIT
export HOME="$h" USERPROFILE="$h" THESEUS_HOME="$h" TMPDIR="$h"
bb -cp src:test:resources -e '
(require (quote [clojure.test :as t]) (quote bb-agent.v1110-rdd-bottlenecks-test))
(let [c (ref t/*initial-report-counters*)]
  (binding [t/*report-counters* c]
    (t/test-vars [(var bb-agent.v1110-rdd-bottlenecks-test/compare-retained-test-runs-without-reexecution)]))
  (System/exit (if (t/successful? @c) 0 1)))'
```

Replace the single-test selection with `clojure.test/run-tests` over `bb-agent.v1110-rdd-bottlenecks-test`, `bb-agent.rdd-journal-test`, `bb-agent.repl-test`, and `bb-agent.v1109-full-rdd-test` for the focused suite run.
