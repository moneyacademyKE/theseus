# ADR 0156 — Preserve per-command shell batch outcomes (v1.154.0)

**Status:** Accepted for the candidate. **Pillar:** Agent Effectiveness.

Batch shell rebuilt each result row and dropped execution and timeout fields already provided by the single-command handler. An actual timeout and a command that explicitly exits 124 therefore looked alike to callers using structured fields. Preserve those fields at the batch row projection, without inferring a timeout from the numeric exit code. Single shell and inline verification already carry the runner's timeout signal; background jobs have a separate lifecycle and are unchanged.

| System | Checked primary evidence | Relevance |
| --- | --- | --- |
| [OpenCrabs](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Documents processing logs showing tool calls and a feedback ledger recording tool executions. | Shows the utility of retaining tool execution facts; the README does not establish per-command timeout semantics. |
| [OpenCode](https://opencode.ai/docs/tools/) | Documents built-in shell execution as a tool. | Comparable agent-facing execution surface; its overview does not establish sequential batch outcome semantics. |
| Theseus | Existing single shell handler already returns explicit execution and timeout metadata. | Forward the same facts in each batch row; no new command execution or parsing. |

Doing nothing avoids a schema addition but preserves ambiguity. Forwarding three existing keys is low complexity and keeps the row's existing output and error fields. False-positive risk is low: no heuristic or exit-code inference, and the probe covers the same exit code with and without timeout. Latency impact was not benchmarked; the change only copies a few map keys per completed command and adds no spawn, I/O, or retries. Deliberately not built: a new classifier, timeout policy, batch retry, or audit ledger.

## Release evidence

Input: sequential shell batch `commands=["sleep 5","exit 124","printf ok"]`, `timeout-ms=500`, `fail_fast=false`, in a disposable directory. In persistent nREPL, call `(get bb-agent.tool.process/handlers "shell")` with those args and `:cwd` set to the disposable home; project `[:status :exit/code :executed? :timeout-ms :timed-out?]`. After reloading the namespace the candidate distinguishes the timeout from explicit exit 124 (1/1 vs 0/1 baseline) and carries execution and timeout-budget metadata on 3/3 rows vs 0/3. Both return the same numeric exits `[124 124 0]`.

The registered regression `batch-shell-preserves-per-command-execution-and-timeout` exercises `tool/handle-tool-request` with the same three inputs. Reproduce from the candidate root with this shell script; the source overlay only replaces the production namespace with the unfixed baseline, leaving the test identical:

```sh
d=$(mktemp -d)
trap 'rm -rf "$d"' EXIT
printf '{}\n' > "$d/probe.edn"
mkdir -p "$d/base/bb_agent/tool" "$d/red" "$d/green" "$d/suite"
git show 3be67f1:src/bb_agent/tool/process.clj > "$d/base/bb_agent/tool/process.clj"
run() {
  h="$d/$1"; cp="$2"; shift 2
  env -i PATH="$PATH" HOME="$h" USERPROFILE="$h" THESEUS_HOME="$h" TMPDIR="$h" \
    bb --config "$d/probe.edn" -cp "$cp" -e "$1"
}
probe='(require (quote bb-agent.compound-aci-prefetch-test)) (let [c (ref clojure.test/*initial-report-counters*)] (binding [clojure.test/*report-counters* c] (clojure.test/test-vars [(resolve (quote bb-agent.compound-aci-prefetch-test/batch-shell-preserves-per-command-execution-and-timeout))])) (System/exit (if (clojure.test/successful? @c) 0 1)))'
run red "$d/base:src:test" "$probe"  # exit 1: 1 test, 1 assertion failure, 0 errors
run green src:test "$probe"          # exit 0: 1 test, 1 assertion pass, 0 errors
run suite src:test '(require (quote bb-agent.compound-aci-prefetch-test)) (let [r (clojure.test/run-tests (quote bb-agent.compound-aci-prefetch-test))] (System/exit (if (clojure.test/successful? r) 0 1)))' # exit 0: 6 tests, 28 assertions
```

Host heal and doctor exited 0, runtime was healthy, and no turns or outbox items were pending. A disposable goal directory without `.git` reproduced the missing-git warning category (1/1); live watcher crashes and split-halt could not be verified without live state. This release does not claim a live regression or override.
