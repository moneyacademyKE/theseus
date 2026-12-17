# ADR 0161 — Run selected tests together in the live REPL (v1.159.0)

**Decision:** Add `vars` to the active `repl_eval` test action. For example, `{"action":"test","vars":["probe.cohort-test/a","b"]}` runs just those two tests with the namespace fixtures and structured test totals. A qualified name establishes the namespace, or callers can specify it explicitly. Existing single-var and whole-namespace actions remain available.

## Comparison and tradeoffs

| Workflow | Feedback path | Tradeoff |
| --- | --- | --- |
| [OpenCrabs README, Terminal UI and tools](https://github.com/opencrabs/opencrabs/blob/main/README.md) | `!cmd` runs a shell command directly and returns output to its conversation; the `bash` tool can use an installed test CLI. | Broad, language-agnostic feedback; the test command owns selection and fixture behavior. |
| [OpenCode README, Agents](https://github.com/anomalyco/opencode/blob/dev/README.md#agents) | Build is the default full-access development agent, with a separate read-only Plan agent. | General development workflow rather than a documented in-process selected-test API in this source. |
| Theseus before (do nothing) | Single-var requests, full namespace, or a hand-written REPL expression using `clojure.test/test-vars`. | No new surface, but one request per test does not run the subset as a group; full-namespace tests can include unrelated failures; manual eval requires assembling counters and fixtures. |
| Theseus candidate | One bounded selection (up to 32 vars) in an existing project REPL, through the same test action. | Adds selector validation and result metadata but delegates actual execution and fixtures to `clojure.test`. |

Web search returned HTTP 429 after retry; public primary documentation was read directly. The meaningful capability is fixture-correct targeted feedback after an edit, not simply shorter syntax: selected tests share one fixture cycle, exclude unrelated failures, and return actionable counters in one call without a new process in a warm REPL. Invalid or missing selections must not silently run a broader suite or report green; the ratchet checks a missing name, a conflicting selector, and a selected test that really fails. A slow fixture or reload can still dominate latency; no wall-clock speedup is claimed. Do not build a test selector language, multi-namespace orchestration, a new runner or dependencies.

## Evidence

Host self-heal and doctor exited 0; the latest receipt reports healthy runtime, zero pending/dead outbox entries, and zero pending turns. The goal-health warning shape (missing git, watcher crash, split halt) was exercised in isolation via `goal-health-graveyard-audit-and-doctor-test` (1 test, 7 assertions passed); this does not verify the reported live workspaces or establish a regression. No live override.

In persistent `repl_eval`, define `hourly-a` and `hourly-b` as passing `clojure.test` tests, `hourly-unrelated` as a failing one, and install an `:once` fixture recording `:before` and `:after` in `hourly-events`. Call `(bb-agent.repl/run-repl-tool! {:cwd fixture-dir :action "test" :vars ["user/hourly-a" "hourly-b"] :reload? false})` in the disposable project with those definitions. Before editing, the qualified-pair selection was unsupported (0/2 selected executions); the candidate returned `:ok`, 2/2 passes, zero failures/errors, and `[:before :after]`, with the unrelated failing test excluded. The on-disk ratchet below is a self-contained replay of the same workflow using a loadable test namespace and default reload.

The deterministic ratchet `bb-agent.v1109-full-rdd-test/repl-runs-a-selected-cohort-with-shared-fixtures` loads an on-disk fixture namespace with three tests, requests two, and checks the exact event order, error handling, and real selected failure. Run from the candidate checkout:

```sh
set -e
h=$(mktemp -d "$PWD/.verify-rdd.XXXXXX")
trap 'rm -rf "$h"' EXIT
mkdir -p "$h/base/bb_agent"
for f in repl repl_ops; do
  git show "94e2fc5:src/bb_agent/$f.clj" > "$h/base/bb_agent/$f.clj" || exit 1
done
for cp in "$h/base:src:resources:test" src:resources:test; do
  p=$(mktemp -d "$h/home.XXXXXX")
  HOME="$p" USERPROFILE="$p" THESEUS_HOME="$p" TMPDIR="$p" bb -cp "$cp" -e '
    (require (quote bb-agent.v1109-full-rdd-test))
    (let [r (binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
              (clojure.test/test-vars [(var bb-agent.v1109-full-rdd-test/repl-runs-a-selected-cohort-with-shared-fixtures)])
              @clojure.test/*report-counters*)]
      (println r)
      (System/exit (if (and (= 1 (:test r)) (zero? (+ (:fail r) (:error r)))) 0 1)))' && echo exit=0 || echo exit=$?
done
```

Baseline: 1 test, 4 passes, 8 failures, exit 1 (`test requires :ns, :var, or :file`). Candidate: the same test, 12 passes, exit 0. The REPL seam does not take an outbox root and the tests perform no sends.

Focused commands (set `HOME`, `USERPROFILE`, `THESEUS_HOME`, and `TMPDIR` to a fresh disposable directory):

```sh
bb -cp src:resources:test -e "(require 'bb-agent.v1109-full-rdd-test 'bb-agent.v1110-rdd-bottlenecks-test) (let [{:keys [fail error]} (clojure.test/run-tests 'bb-agent.v1109-full-rdd-test 'bb-agent.v1110-rdd-bottlenecks-test)] (System/exit (if (zero? (+ fail error)) 0 1)))"
```

Focused: 8 tests, 74 assertions, exit 0. `bb test:e2e:tool-advertisement` passed 4 tests, 27 assertions (exit 0; synthetic provider and explicit disposable outbox roots). `bb lint` reported zero errors and warnings, and `bb test-roster` reported zero never-run and ghost suites (both exit 0). `bb anti-slop src/bb_agent/repl.clj src/bb_agent/repl_ops.clj src/bb_agent/tools.clj test/bb_agent/v1109_full_rdd_test.clj` passed with zero findings on all four paths. Runner-wide gates and certification remain with the release runner.
