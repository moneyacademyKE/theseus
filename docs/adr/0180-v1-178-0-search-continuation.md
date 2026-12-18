# ADR 0180 — Continue bounded workspace searches (v1.178.0)

**Decision:** Add stateless pagination to the active `search` tool. Pillar: Agent Effectiveness.

## Problem and scope

A repository-wide rename or reference audit can exceed the existing 50-result cap. `:truncated?` said there was more, but identical searches returned the same head. Agents had to guess at path partitions or leave the workspace tool for shell searches. This is one substantial feature: agents can enumerate a broad result set in bounded responses without changing the path, query, or filters. Line and files-only searches are two modes of the same capability, not separate release outcomes.

The runner reported healthy runtime, zero pending/dead outbox items, zero pending turns, and a clean heal dry-run. Doctor reported an advisory across 41 goal workspaces (17 missing Git, two watcher crashes, one split halt). A disposable single workspace without Git reproduced the warning shape (`missing-git=1`); the watcher-crash and split-halt reports were not independently verified. There is no evidence here of a current runtime regression, and this candidate does not change goal state or watcher behavior.

## Comparable workflows

| Project | Checked primary evidence | What to take from it |
| --- | --- | --- |
| OpenCrabs | [README, Tool System: File & Code](https://github.com/opencrabs/opencrabs/blob/main/README.md#-tool-system) documents `glob` for path patterns and `grep` for regex content searches. This section does not document continuation. | Keep search in the regular agent tool workflow, with explicit path and content filters. |
| OpenCode | [Tools: Grep](https://opencode.ai/docs/tools/#grep) documents paths, line numbers, previews, `path`/`include`/`caseSensitive`/`limit` narrowing, a 100-line default, and a 30-second timeout. The Grep section does not document a continuation argument. | Bound result size and keep narrowing available; narrowing alone cannot enumerate an unchanged broad query. |
| Theseus baseline | `search` reports truncation at 50 rows without a way to request the rest. | Doing nothing saves code and sorting cost but leaves the workflow incomplete. |
| Theseus candidate | `max_results` is 1–50 (default 50). Pass `:next-offset` back as `offset` with the same search parameters. | Use a small, stateless continuation contract rather than adding an index, cursor store, or durable snapshot. |

## Design and tradeoffs

Both result modes share one page boundary and use one extra matching row to decide whether to return `:next-offset`. Order is by path, then line number; context lines do not consume result slots. Existing filters and path checks remain in place. Invalid bounds return an error instead of silently serving a page. An empty continuation doesn't generate the first-page case-insensitive suggestion.

The unchanged matching rules should not create new false positives; lookahead avoids advertising a page when the last page is exactly full. Edits or renames between requests can shift offsets and cause repeat or missed rows, so restart the search after changes. Sorting adds O(F log F) CPU for F candidate files (already collected by the walk), and deep pages rewalk and rescan preceding matches; page size is an output bound, not a scan-time bound. Existing caches can help but are not a snapshot. No latency improvement is claimed. Narrow by glob or path if rescans are costly. Deliberately not built: cached snapshots, global match counts, streaming, a search index, or Web Deck changes.

## Release receipt

Persistent nREPL: dispatch `search` via `bb-agent.tool/execute-tool-request` on a disposable fixture of 57 `before\nHit\nafter\n` groups and 54 reverse-created `unit-NN.txt` files containing `hit`. Request offsets 0 and 50 at `max_results=50`, using case-insensitive line context and glob-filtered files-only mode respectively. Baseline returns `:ok` twice but repeats the first 50 rows in each mode with no cursor: **50/57 unique lines**, **50/54 unique files**. Candidate returns `:ok` on all four calls, with pages **50+7** and **50+4**, offsets `[50 nil]`, and **57/57 unique lines**, **54/54 unique files**. Regex + case-insensitive `max_results=2, offset=2` moves from 50 rows to lines `[8 11]` with `:next-offset 4`; negative offset and zero limit go from `:ok` to `:error` (2/2 rejected).

Regression ratchet: `search-continuation-covers-the-result-set` in `bb-agent.v174-multi-edit-and-search-context-test`; the existing files-only chaos probe now also checks a two-page round trip. The exact test against the unfixed source overlay exits **1** (19 failed assertions, no errors, including `[nil nil]` instead of `[50 nil]`); the candidate suites exit **0** with **7 tests / 68 assertions**, including all **220/220** deterministic chaos probes.

Reproduce from the candidate checkout, with freshly disposable `THESEUS_HOME`, `HOME`, `USERPROFILE`, and `TMPDIR` for each process (existing outbox probes use temporary roots and stubbed sends):

```sh
bb -Duser.home="$HOME" -e '(require (quote bb-agent.v174-multi-edit-and-search-context-test) (quote bb-agent.chaos-certification-test)) (let [{:keys [fail error]} (clojure.test/run-tests (quote bb-agent.v174-multi-edit-and-search-context-test) (quote bb-agent.chaos-certification-test))] (System/exit (if (zero? (+ fail error)) 0 1)))'
```

To absence-gate without touching the candidate files, use the baseline checkout revision and prepend the two old sources to the classpath while keeping the candidate test:

```sh
mkdir -p "$HOME/baseline/bb_agent/tool"
for f in bb_agent/tool/file_search.clj bb_agent/workspace_tool_schemas.clj; do
  git show "3fad09f27d180248c30885c617ab48538387cc81:src/$f" > "$HOME/baseline/$f"
done
bb -Duser.home="$HOME" -cp "$HOME/baseline:src:test" -e '
(require (quote bb-agent.v174-multi-edit-and-search-context-test))
(binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
  (clojure.test/test-vars [(resolve (quote bb-agent.v174-multi-edit-and-search-context-test/search-continuation-covers-the-result-set))])
  (prn @clojure.test/*report-counters*)
  (System/exit (if (zero? (apply + ((juxt :fail :error) @clojure.test/*report-counters*))) 0 1)))'
```
