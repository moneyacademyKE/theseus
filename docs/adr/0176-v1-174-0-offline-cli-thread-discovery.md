# ADR 0176: v1.174.0 — Find saved CLI threads offline

**Status:** Accepted for the candidate · **Pillar:** Agent Effectiveness

## Decision

Add `bb session find QUERY [--limit N] [--after THREAD]` to recover a named CLI conversation when the operator remembers what was said but not what it was called. This is one substantial workflow addition: finding the thread and turn no longer requires knowing the thread name first. Results are EDN locators, one per matching thread, in alphabetical order. For example, after `bb session find needle --limit 1`, use the returned `:next-after` in `bb session find needle --limit 1 --after alpha`, or inspect the hit with `bb session history alpha --from 1 --limit 1`. The cursor is an exclusive name boundary, not a snapshot. A final scan can return an empty page. The count of unreadable threads applies only to threads examined on that page.

| Approach | Utility | Cost and tradeoff |
| --- | --- | --- |
| Do nothing: `session history THREAD --query TEXT` | Read-only search when the thread name is already known | No new complexity, but operators must recover the name themselves |
| [OpenCrabs README](https://github.com/opencrabs/opencrabs/blob/main/README.md), `session_search` tool table | Search over past session messages via `session_search` | Broad coverage; copying the storage model would require a new data path |
| [Codex TUI slash command definitions](https://github.com/openai/codex/blob/main/codex-rs/tui/src/slash_command.rs) | `/resume` reopens a saved chat and `/fork` branches the current chat | Distinguishes recovery from branching; this source does not establish transcript search |
| Theseus `session find` | Case-insensitive cross-thread discovery from existing named CLI transcripts, without a provider or an active turn | Sorts filenames, then reads eligible transcripts until the page fills or candidates run out; miss latency grows with archive size |

Recommend the read-only scan over doing nothing or building an index. Literal substrings may match generic text; one first-match locator per thread deliberately avoids duplicate results and leaves context inspection to `session history`. The result cap bounds output, not work; no archive-scale latency claim. No semantic ranking, snippets, cross-channel search, index, migrations, repair, dependencies, or live service changes.

## Release receipt

- **Offline CLI thread discovery.** Persistent nREPL replay through `bb-agent.cli/-main` with a disposable home: `session find needle --limit 1` and `session find needle --limit 1 --after alpha` went from 0/2 successful requests (both exit 2) to 2/2 (one locator each: `alpha` turn 1, `beta` turn 0). Fixture: assistant text `Needle` after one ordinary alpha turn, user text `NEEDLE` in beta, plus a corrupt named file, a tool-only transcript and a Telegram transcript. `session history alpha --query needle` remained 1/1 and returned turn 1.
- **Regression ratchet:** `e2e.cli-agent-test/named-cli-find-recovers-unknown-threads-offline` exercises real CLI subprocesses, pagination, the history handoff, invalid flags, corrupt and non-dialogue inputs, and unchanged transcripts. `bb test:e2e:cli-agent` passed (11 tests, 96 assertions); `bb test:e2e:session-persistence` passed (4 tests, 19 assertions). All focused suites ran with disposable `HOME`, `USERPROFILE` and `THESEUS_HOME`; the fixture sets an explicit temporary outbox root. `bb lint` and the four-file `bb anti-slop` audit also exited 0.

Host heal and doctor exited 0 and runtime health was OK. A synthetic archived workspace reproduced missing-git, watcher-crash and split-halt warning markers together (one of one fixture workspaces). That confirms the warning shape, not the cause, recency, or user impact of the host's 41-workspace warning. No live state was accessed and no live override is claimed. At handoff the runner still owns the full gates, stamp, publication, binary swap, and Telegram check.
