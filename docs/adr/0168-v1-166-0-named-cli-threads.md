# ADR 0168 — Named CLI threads (`v1.166.0`)

## Decision

Add `bb agent --thread NAME PROMPT` to create or continue a named conversation across independent CLI processes. This is one substantial feature: alternate between two ongoing jobs, then pick up one with its own history and original workspace without copying a transcript or changing global config back and forth.

```sh
bb agent --thread review "Review the error handling"
bb agent --thread notes "Draft the release notes"
bb agent --thread review "Which of those errors should we test first?"
```

Names are 1–64 lowercase ASCII letters, digits or hyphens and start with a letter or digit. Names are shared by invocations using the same Theseus home. A new name uses the configured working directory or caller's directory; on reuse the saved workspace wins. Restore a missing workspace or pick a new name rather than silently running tools in another directory. Put `--ask` before `--thread` for interactive approval. Plain `bb agent PROMPT` still uses the default conversation; use `bb agent -- "--thread ..."` for a literal leading flag. This is conversation routing, not a filesystem sandbox or access-control boundary.

## Comparison and tradeoffs

| System | Pattern verified in primary docs | Implication for Theseus |
| --- | --- | --- |
| [OpenCrabs](https://github.com/opencrabs/opencrabs/blob/main/README.md) | Durable SQLite chat sessions, history compacted in place, and isolated Telegram group sessions keyed by chat ID. | Use a stable session key and reuse the existing history pipeline; don't add a second store. |
| [Claude Code](https://code.claude.com/docs/en/cli-reference) | `--name` names a session, `--resume` selects an ID or name, and `--continue` picks the most recent conversation in the current directory. | Prefer explicit selection for scripts rather than choosing the most recent job implicitly. |
| Theseus | One explicit name for creation and resumption; workspace follows the established thread. | Useful in short-lived CLI invocations without a picker or a new service. |

Doing nothing has no implementation cost, but unrelated jobs keep sharing one CLI transcript. The recommendation reuses the active CLI dispatcher, core turn path, and existing session metadata and transcripts. The added metadata lookup and workspace validation are local; no extra model request is required for routing. Longer resumed histories can still increase provider latency and context cost; neither production latency nor token savings was measured. Reusing the wrong valid name can still pick the wrong history; defaulting to explicit names and refusing missing saved workspaces reduces accidental cross-job or cross-directory execution, not typos that happen to be valid names. We did not build fuzzy matching, automatic resumption, a picker, renamed or forked sessions, workspace migration, new concurrency guarantees, or Web Deck changes.

## Verification receipt

- Persistent isolated nREPL replay of active `bb-agent.cli/-main` dispatch: five thread cases (create, resume, `--ask`, missing prompt, invalid name) went from **0/5** intended results to **5/5**; the unflagged control still took the default route. This dispatch probe stubbed the turn; it did not prove persisted history or tool behavior.
- Registered `bb test:e2e:cli-agent`: `named-cli-thread-replays-only-its-own-history` ran separate CLI processes for `review`, `other`, resumed `review`, and an unflagged control. Against baseline, **0/4** expected user-message histories matched and all **3/3** invalid or stale inputs reached the loopback provider. On candidate, **4/4** histories matched and **0/3** rejected inputs reached it (exits `2, 2, 1`). `named-cli-thread-keeps-relative-tool-paths-in-its-workspace` read the same relative `marker.txt` with distinct contents in two temporary directories after switching configured `:cwd`: **0/2 → 2/2** expected marker reads. Archived baseline `920e89d` with identical candidate tests: **9 tests, 58 assertions, 6 failures, 0 errors, exit 1**; candidate: **9 tests, 58 assertions, 0 failures, 0 errors, exit 0**. The fixtures explicitly use a temporary `:outbox-root` and fake or loopback providers.
- Host evidence: heal and doctor exited 0, runtime was healthy with no pending or dead outbox items and no pending turns. The retired-goal workspace warning reproduced with inert fixture state; the underlying live workspace findings were not independently inspected. No verified live override.

Reproduce from the candidate checkout using fresh homes for each side:

```sh
set -eu
root=$(mktemp -d "$PWD/.cli-release.XXXXXX")
trap 'rm -rf "$root"' EXIT
mkdir "$root/baseline" "$root/before" "$root/after"
git archive 920e89d | tar -x -C "$root/baseline"
cp test/e2e/cli_agent_test.clj "$root/baseline/test/e2e/cli_agent_test.clj"
run_cli_suite() (
  export THESEUS_HOME="$1" HOME="$1" USERPROFILE="$1" TMPDIR="$1"
  cd "$2"
  bb -Djava.io.tmpdir="$1" test:e2e:cli-agent
)
before=0
run_cli_suite "$root/before" "$root/baseline" || before=$?
printf 'Baseline exit: %s\n' "$before"
test "$before" -eq 1
run_cli_suite "$root/after" "$PWD"
```

## Runner repair pass

The original audit rejected `cli.clj` at 519 lines and flagged the interactive-approval test's name as a possible secret: the suffix beginning at `sk-` matched the token pattern. No credential was involved. Extracting the prompt command into `bb-agent.cli-agent` leaves command dispatch and default cwd resolution in `bb-agent.cli` (488 lines; the new namespace is 41 lines). Renaming the test to `interactive-approval-via-ask-flag` preserves its body. The new namespace is included in certification's source-size coverage; no new durable state is written.

- In a persistent nREPL with disposable homes and explicit temporary `:outbox-root`, `bb-agent.anti-slop/scan-paths` matched the original score 48 with 2 findings across 2 files. `bb-agent.cli/-main` routed four controlled inputs identically before and after extraction: existing thread to saved cwd, fresh `--ask` thread to configured cwd with approval, escaped literal to the default route, and plain prompt to the default route (4/4 each).
- `bb anti-slop src/bb_agent/cli.clj test/e2e/cli_agent_test.clj` reproduced exit 1. The same command with `src/bb_agent/cli_agent.clj` and `src/bb_agent/certification.clj` included returned score 0, 0 findings across 4 files, exit 0. `bb lint` passed with no errors or warnings.
- Repeated the regression ratchet above with the renamed test: archived `920e89d` failed 6 assertions in the two named-thread tests, with no errors (exit 1); the final repaired candidate passed all 58 assertions in 9 tests (exit 0). The component-wiring namespace also passed (7 tests, 36 assertions) using the checkout's default Babashka classpath.
