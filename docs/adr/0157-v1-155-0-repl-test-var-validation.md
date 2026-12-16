# ADR 0157 — Reject ordinary vars in the REPL test action (v1.155.0)

**Status:** Proposed · **Pillar:** RDD

## Context and decision

`repl_eval`'s `test` action resolves a qualified var and invokes `clojure.test/test-var` with counters initially set to `:test 1`. `test-var` does nothing for a var without `:test` metadata, so a resolved ordinary function can report a green test despite executing no test body. Check the same metadata that `test-var` consumes in the shared remote form in `repl_ops.clj`, next to the existing missing-var check. The active tool and direct REPL operations callers then receive the existing error shape with a specific message. Namespace and file selections use the separate `run-tests` branch, which is unchanged; shell-driven tests are also unchanged.

| Workflow | Checked behavior or documented capability | Tradeoff |
| --- | --- | --- |
| Theseus: do nothing | Ordinary `join` resolves and reports `:ok`, `:test 1`, `:pass 0` | No change cost, but misleading feedback can end an RDD loop early. |
| Theseus: validate at target (recommended) | Inspect resolved var's `:test` metadata before single-var dispatch | One local predicate in the remote eval; no extra lookup over the network or additional process. |
| [OpenCrabs README](https://github.com/opencrabs/opencrabs/blob/main/README.md#-tool-system) | Advertises CLI access via `bash` and output optimization for supported commands | Shell-based feedback can delegate validation to a project runner; replacing the resident REPL path would add invocation and lose session-local test vars. |
| [OpenCode built-in tools](https://opencode.ai/docs/tools/) | Documents shell command execution as a built-in tool capability | Good for project test commands; the shell interface by itself does not validate Theseus's resident var selection. |

The public docs describe general interfaces, not exhaustive proof of what either peer can do. Search returned no relevant result; comparison uses direct primary reads. The benefit is a truthful, actionable error instead of false green. False-positive risk is low: the check uses the same `:test` gate as `test-var`, not an assertion count (a legitimate test body can have zero assertions). No extra REPL round trip; no latency benchmark claimed. No changes to test discovery, counters, retries, shell workflows, dependencies, or durable state.

## Verification

Host evidence: heal dry-run and doctor exit 0, runtime health OK on v1.153.0, no queued/dead outbox items or pending turns. Doctor warned about 41 goal workspaces (17 missing Git, 2 watcher crashes, 1 split halt). In the candidate nREPL, `bb-agent.goal.health/format-health` over `audit-goals` on three disposable fixture directories (no `.git`; valid detached `.git/HEAD` plus `watch.err` containing `ExceptionInfo`; valid detached `.git/HEAD` plus only `logs/halt-bundle.edn`) returned `3 goal workspace(s): missing-git=1, watcher-crashes=1, split-halt=1`. This reproduces the warning shape, not a live failure: the receipt does not establish whether the artifacts are transient, historical or active, and live logs/state were not accessed. No live override.

Persistent nREPL probe via `repl_eval`: in one disposable worktree session, run `bb-agent.repl/run-repl-tool!` with `{:action "eval" :code "(require '[clojure.string] '[clojure.test :as t]) (t/deftest hourly-probe (t/is (= 2 (inc 1))))"}`. In that same target session, call the tool with `{:action "test" :reload? false :var v}` for each input below. Before editing, probed the resident path; replayed the matched three-input set by loading checkout HEAD `e562118`'s `repl_ops.clj` and then reloading the candidate namespace. Setup returned `:ok`.

| Input (3 requests per arm) | Before | After |
| --- | --- | --- |
| `clojure.string/join` | `:ok`, test 1/pass 0/fail 0/error 0 | `:error`, `var has no clojure.test test: clojure.string/join` |
| `clojure.string/no-such-var` | `:error`, var not found | Same |
| `user/hourly-probe` | `:ok`, test 1/pass 1/fail 0/error 0 | Same |

False greens: 1/3 → 0/3; both controls unchanged. Regression ratchet: `bb-agent.v1110-rdd-bottlenecks-test/test-var-rejects-resolved-non-test-vars`. Run with a fresh disposable home for each arm (the REPL test seam has no outbox):

```sh
h=$(mktemp -d "$PWD/.hourly-test.XXXXXX")
trap 'rm -rf "$h"' EXIT
export HOME="$h" USERPROFILE="$h" THESEUS_HOME="$h" TMPDIR="$h"
# Baseline arm: only load the unchanged implementation over the test namespace's implementation.
git show e562118:src/bb_agent/repl_ops.clj > "$h/repl_ops.clj"
bb -cp src:resources:test -e '
(require (quote bb-agent.v1110-rdd-bottlenecks-test))
(load-file (str (System/getenv "HOME") "/repl_ops.clj"))
(binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
  (clojure.test/test-vars [(var bb-agent.v1110-rdd-bottlenecks-test/test-var-rejects-resolved-non-test-vars)])
  (let [{:keys [fail error] :as counts} @clojure.test/*report-counters*]
    (println counts) (System/exit (if (zero? (+ fail error)) 0 1))))'
# Candidate arm: use a fresh disposable home, without loading the baseline.
bb -cp src:resources:test -e '
(require (quote bb-agent.v1110-rdd-bottlenecks-test))
(let [{:keys [fail error]} (clojure.test/run-tests (quote bb-agent.v1110-rdd-bottlenecks-test))]
  (System/exit (if (zero? (+ fail error)) 0 1)))'
```

Baseline exited 1 (1 test, 3 passed assertions, 1 failed, 0 errors), specifically actual `[:ok nil]` instead of the expected non-test diagnostic. Candidate focused registered suite exited 0 (5 tests, 27 assertions, no failures/errors).
