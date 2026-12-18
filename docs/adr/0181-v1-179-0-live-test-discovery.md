# ADR 0181 — Discover focused tests in the live REPL (v1.179.0)

## Decision

Add `repl_eval` inspection with `kind: "tests"` and either a `target` namespace or `file`. It lists actual live `clojure.test` vars in deterministic order, includes total and match counts, and accepts a case-insensitive substring query and a bounded limit. If the entire nonempty selection fits, send the returned `test/run` map back to the same `repl_eval` session to run exactly those vars without reloading. The normal fixtures, verdict and journal apply. A truncated or empty response does not offer a runnable selection. Discovery may load a namespace that is not yet loaded; it does not run tests or their fixtures and does not reload an already-loaded namespace.

This is one substantial RDD feature: a user can go from an unfamiliar live namespace or changed file to an exact, journaled verdict without reconstructing test symbols or reloading away live state. Filtering and the execution handoff are parts of the same outcome, not separate release items.

## Comparison and tradeoffs

| Approach | Checked primary source / capability | Utility and cost |
| --- | --- | --- |
| OpenCrabs | [README](https://github.com/opencrabs/opencrabs/blob/main/README.md), Tool System: Bash execution and file tools | Flexible discovery through commands and source reads, but does not itself supply this live Clojure selection contract. |
| OpenCode | [README](https://github.com/anomalyco/opencode/blob/dev/README.md), FAQ: built-in LSP support and terminal UI | Editor/language intelligence is useful for finding source symbols; source symbols alone do not prove the current nREPL contains a runnable test var. |
| Do nothing | Existing Theseus test action accepts explicit vars and can replay completed runs | No implementation cost, but first-time selection still needs custom REPL code or source inspection and manual argument construction. |
| Recommended | Runtime test metadata and existing exact-selection endpoint | One inspection evaluation, no dependency, with a direct handoff to existing fixtures and journal. |

Substring matching can include unintended similarly named vars; inspect the exact names before running. Detection uses live `:test` metadata, not a source-name heuristic. Namespaces may change between discovery and execution; the normal runner validates the selection. Inspection scans and sorts the namespace and is subject to the existing nREPL timeout; initial namespace loading can dominate latency. Output is bounded, and no request silently runs a partial selection. No background index, new journal format, fuzzy ranking, automatic execution, or cross-namespace search was added. No latency improvement is claimed.

## Verification

In persistent `repl_eval`, call `bb-agent.tool/handle-tool-request` with `:tool/name "repl_eval"` and `:tool/args {:action "inspect" :kind "tests" :target "inventory.demo-test" :query "FAST"}` using a disposable workspace, session and outbox. Load a namespace containing `a-fast`, `m-fast`, `z-other`, an ordinary `fast-helper`, and an each fixture; increment a counter once in each fixture and body. Before, all five discovery requests (unfiltered target, file with limit 1, no match, nonexistent target, and `FAST`) returned invalid inspect. After, the central `FAST` request returned `:ok`, **2/3** tests and no helper, with **0** fixture/body calls during discovery. Submitting the returned map returned **2 tests / 2 passes**, zero failures/errors, **4** fixture/body calls, and a run ID. The deterministic test also covers bounded results with no partial runner, an empty match, and a missing namespace.

Regression: `bb-agent.v1110-rdd-bottlenecks-test/live-test-discovery-to-focused-verdict`. From the checkout:

```sh
set -eu
d=$(mktemp -d "$PWD/.rdd-check.XXXXXX")
trap 'rm -rf "$d"' EXIT
env HOME="$d" THESEUS_HOME="$d" USERPROFILE="$d" TMPDIR="$d" bb -e '
(require (quote bb-agent.v1110-rdd-bottlenecks-test) (quote bb-agent.rdd-journal-test))
(let [r (clojure.test/run-tests (quote bb-agent.v1110-rdd-bottlenecks-test) (quote bb-agent.rdd-journal-test))]
  (System/exit (if (clojure.test/successful? r) 0 1)))'
```

Exit **0**, **13 tests / 134 assertions**, no failures or errors. The discovery fixture uses an explicit temporary outbox. An unrelated recovered path-lock diagnostic appeared on stderr. In disposable homes, `bb lint` reported zero errors and warnings, `bb test-roster` found all 313 suites named and required, and `bb anti-slop src/bb_agent/{repl,repl_ops,tools}.clj test/bb_agent/v1110_rdd_bottlenecks_test.clj` reported no findings; all three exited **0**. This adds a missing capability rather than repairing a confirmed live defect.

Host dry-run heal and doctor exited 0; the host runtime was healthy with zero pending turns and no pending/dead outbox items. A disposable goal workspace reproduced missing-Git, watcher-crash marker, and split-halt warning shapes; it cannot establish the age, causes or activity of host goal warnings. No live override.
