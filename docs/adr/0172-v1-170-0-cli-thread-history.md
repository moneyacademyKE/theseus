# ADR 0172: Inspect named CLI thread history offline (v1.170.0)

## Decision

Ship `bb session history THREAD [--from INDEX] [--limit N] [--query TEXT]` as one substantial Agent Effectiveness feature. Someone returning to a named `bb agent --thread` can recover the last decision, search earlier exchanges, and page through the results before deciding whether to resume. Previously neither `session list` nor `session current` returned dialogue; the alternatives were reading internal state by hand or sending another prompt.

```sh
bb session history review
bb session history review --query needle --limit 2
bb session history review --query needle --from 4
```

Output is one EDN map with the thread, total persisted turn count, and chronological dialogue rows. Indices are zero-based and `:next-from` is inclusive; repeat the same query when following the cursor. The default is the latest 20 rows, or the first 20 matches with a query. The ceiling is 100 rows per call. No match is an empty page (exit 0); missing or unreadable history exits 1 without repair; invalid arguments exit 2.

## Alternatives and tradeoffs

| System | Checked primary docs | What to borrow or leave out |
| --- | --- | --- |
| OpenCrabs | [README, CLI reference](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md): `session list` inventories sessions and `session get <id>` shows details and recent messages. | Borrow direct inspection without requiring a new prompt. Use Theseus's existing thread names instead of adding another ID lookup. |
| Claude Code | [CLI reference](https://code.claude.com/docs/en/cli-reference.md): `--continue` loads the latest conversation in the current directory; `--resume` targets a session; `--fork-session` gives the resumed session a new ID. | Keep explicit targeting, but make inspection separate from resuming or forking. |
| Do nothing | Existing Theseus metadata commands and prompt-based continuation. | Zero implementation cost, but the operator still needs internal EDN knowledge or another provider turn to recover the decision. |
| Recommended | Named dialogue pages, literal search and an index cursor in the existing session command. | No new dependencies, files, providers, or indexes. Each call parses the persisted vector; worst case search scans all turns. The cap limits rows, not bytes or read latency. A cursor is not a snapshot across thread resets. |

Search is case-insensitive literal substring matching, not semantic retrieval: broad queries may match incidental mentions and paraphrases will not match. Only persisted user text and assistant final text are searched and printed, not tool results, offload files, or compaction state. Dialogue can itself be private; the output is for local inspection, not a sanitized share export. No cross-thread search, mutation, recovery, or new storage format. Large-history latency was not benchmarked.

## Live disposition

Host supplied verified `main` at `3be67f13aa20fdd2990f601c306eca064064a72c` with no occupied overlap. The candidate base was `ed9cd25` (v1.169.0). Live v1.153.0 runtime was healthy; heal dry-run and doctor exited 0 and pending/dead counts were zero. Doctor separately warned about goal workspaces (41 total, 17 missing Git, two watcher crashes, one split halt). A disposable fixture with one workspace lacking `.git`, `watch.err` containing `ExceptionInfo`, and a nested `logs/halt-bundle.edn` reproduced all three counters as 1. That verifies the warning shape, not the cause, recency, or whether those live findings were transient. No live state was inspected, no regression was confirmed, and there is no pillar override.

## Reproduction and regression ratchet

Persistent nREPL ran the same `bb session history` commands before and after editing, with three home variables pointed at a fresh fixture directory. Seed `state/sessions/cli-thread-review.edn` with 24 maps containing `:user/input` (`routine N` for even indices, `NeEdLe N` for odd indices) and `:assistant/final` (`ack`); put a matching row in a second thread. At base, all 3 invocations exited 2 with no dialogue. Candidate: `bb session history review` returned indices 4–23 (20/24); add `--query needle` for indices 1–23 odd (12/12); add `--from 20` for 21 and 23 (2/2). All 3 exited 0. The separate thread did not contribute a match.

`e2e.cli-agent-test/named-cli-history-inspects-saved-dialogue-offline` also tests the cursor, assistant-only matches, exclusion of tool results, invalid arguments, missing and corrupt files, and an unchanged history/outbox. To run the exact focused ratchet, use a fresh temporary home for each run (the test creates its own child home and points its fixture config at a temporary outbox):

```sh
d=$(mktemp -d "${TMPDIR:-/tmp}/theseus-170-ratchet.XXXXXX")
HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" bb -cp src:test:resources -e '
(require (quote [clojure.test :as t]) (quote e2e.cli-agent-test))
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [(var e2e.cli-agent-test/named-cli-history-inspects-saved-dialogue-offline)])
  (System/exit (if (zero? (+ (:fail @t/*report-counters*) (:error @t/*report-counters*))) 0 1)))'
```

For the absence check, extract `git archive ed9cd25` into a disposable directory, copy only the candidate `test/e2e/cli_agent_test.clj` into it, and run the focused command there. Baseline: exit 1, 16 failures and 0 errors (valid calls exit 2). Candidate: exit 0, 23 assertions passed, 0 failures/errors. `bb test:e2e:cli-agent` in a disposable home passed 10 tests / 81 assertions.

### Runner repair: CLI file size

The runner rejected one finding despite exit 0: `file-loc-ceiling` in `cli.clj` (517 lines, limit 500). Move only the history argument parser and handler into the existing `cli-agent` namespace, alongside thread ID validation; keep dispatch and the usage/exit callback in `cli.clj` (now 490 lines). No gate or release stamp changes.

Persistent nREPL replayed the three commands above against the same 24-turn fixture before and after the move: 3/3 exited 0 in both runs, with the same 20, 12, and 2 row indices. With fresh disposable homes, run `bb anti-slop src/bb_agent/cli.clj src/bb_agent/cli_agent.clj src/bb_agent/session.clj test/e2e/cli_agent_test.clj` against an archive of the pre-repair candidate (`3fe22bc`) and then the repaired worktree: 1 → 0 findings across 4 files (score 8 → 0, exit 0 both times).

The isolated `named-cli-history-inspects-saved-dialogue-offline` ratchet was rerun with the command above: the feature-absent archive (`ed9cd25`) still exits 1 (16 assertion failures, valid calls exit 2); the repaired candidate exits 0 (23 passing assertions). `bb test:e2e:cli-agent` again exits 0 (10 tests / 81 assertions); the focused `bb-agent.session-test` and `e2e.session-persistence-test` suites also pass.
