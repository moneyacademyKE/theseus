# ADR 0173 — Scoped REPL test history (`v1.171.0`)

Status: Accepted for the RDD release candidate.

## Decision

A live `repl_eval` test response already carries a verdict and, when available, a precise failing-test selector (ADR 0169). The old journal kept only successful calls, leaving the failing selector stranded in the original tool response. After compaction or a REPL restart, an agent could search the journal but could not reliably recover its own completed test runs or replay a failure without guessing.

Use `repl_eval` with `{"action":"history","kind":"test"}` to recover completed runs from the current session and canonical workspace. It returns structured `:test/summary` and, when available, `:test/rerun` (pass that map back to `repl_eval` in the same workspace after reloading or re-establishing the test definitions if needed). `query` and `limit` apply after scope selection. A transport or load failure without counters is not a completed test. Unattributed legacy rows are not guessed into a scope; plain `history` keeps its original successful-call view. This is a single substantial feature: recovering failed live test runs across loss of REPL state is now a supported workflow rather than transcript archaeology or a broad rerun.

## Alternatives and tradeoffs

| Approach | Evidence model | Complexity vs. utility |
| --- | --- | --- |
| [OpenCrabs Bang Operator and CLI reference](https://github.com/opencrabs/opencrabs/blob/main/README.md#cli-reference) ([primary README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md)) | `!cmd` output lands in the initiating conversation with working-directory context; `opencrabs chat --session` resumes a conversation. | Good attribution without a test-specific interface; a resumed transcript is still not a structured Clojure test selector. |
| [OpenCode built-in tools](https://opencode.ai/docs/tools/) | Built-in shell execution is a general feedback path. | Language-agnostic; the documented shell capability alone does not supply a scoped Clojure verdict or rerun selector. |
| Do nothing | Successful journal rows plus the original immediate test response. | No implementation cost; failure recovery still depends on retaining the response. |
| Recommended: extend the existing journal | Select finished tests by workspace and session, retain counters and the already-built rerun map. | No new file, server, dependency, or test runner. Pays for an additional small record on failed runs and one scope/filter pass over the journal read. |

The comparison is limited to the checked public docs; it does not assert that either peer lacks other integrations. False positives matter more than backfill: absent attribution does not match, a different workspace or session does not match, and an abort is not inferred to be a test failure. Workspace aliases resolve through the managed REPL's canonicalization. This is a scoped view, not a sandbox or access-control boundary. A saved result describes a past run, not the current source. History makes no REPL round trip. The scan is still linear in the existing journal, and failure records add growth; response limiting does not cap scan cost. No production latency or failure-rate measurement is claimed. No automatic reruns, new retention policy, raw failure messages, backfill, cross-session report, or Web Deck work.

## Empirical receipt

Pillar: **RDD**, no live override. Host verified canonical `main` at `3be67f13aa20fdd2990f601c306eca064064a72c`, with no occupied paths. Candidate baseline `19d9290` includes that ancestor. Dry-run heal and doctor exited 0, and runtime was healthy, with no pending/dead outbox entries or pending turns. Doctor's warning listed 41 goal workspaces (17 missing git, 2 watcher crashes, 1 split halt). The disposable `goal-health-graveyard-audit-and-doctor-test` reproduced the diagnostic mechanism on synthetic inputs (1 test, 7 assertions, exit 0), not the live counts or their cause; these cannot be verified from the supplied read-only observation. No live regression was established and no goal changes were made.

Before editing, the persistent nREPL probe called `bb-agent.repl/run-repl-tool!` four times with `action=test`, `var=user/journal-probe`, and `reload?=false`, after defining a one-assertion test via eval for each case: workspace A/session mine failed then passed, A/other passed, and B/mine passed. Calling `action=history`, `kind=test` for A/mine returned `:ok` both times. Before: 7 mixed rows, 0/2 owned runs recoverable with structured counters, 0/1 failure selectors, 7/7 rows not attributable to A/mine. After reloading the changed namespaces and replaying: 2 rows, 2/2 owned verdicts (`fail` counts 1 and 0), 1/1 selector, and 0/2 unrelated/unattributed rows. The registered test below replays that same workflow with `user/history-probe` and additionally stops its disposable REPL before the read, checks abort exclusion, and checks query, limit, alias and legacy behavior.

### Regression ratchet

`bb-agent.rdd-journal-test/completed-test-history-recovers-reruns-in-scope` is registered in the existing suite. The same test file ran in isolation on archived baseline source and candidate source. Baseline: exit 1, 5 failures and 13 passes, no errors (mixed rows, missing counts/selector, missing attribution, missing session not empty). Candidate: exit 0, 18 passes, no errors.

```sh
set -eu
root=$PWD
scratch=$(mktemp -d "$root/.rdd-test.XXXXXX")
trap 'rm -rf "$scratch"' EXIT
mkdir "$scratch/baseline"
git archive 19d9290 src bb.edn | tar -xf - -C "$scratch/baseline"
for phase in baseline candidate; do
  tree=$root
  if [ "$phase" = baseline ]; then tree=$scratch/baseline; fi
  d=$scratch/$phase-home
  mkdir "$d"
  rc=0
  (cd "$tree" && HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" TMPDIR="$d" bb -cp src -e '
    (do (System/setProperty "java.io.tmpdir" (System/getenv "TMPDIR"))
        (load-file (first *command-line-args*))
        (let [r (ref clojure.test/*initial-report-counters*)]
          (binding [clojure.test/*report-counters* r]
            (clojure.test/test-vars
              [(resolve (quote bb-agent.rdd-journal-test/completed-test-history-recovers-reruns-in-scope))]))
          (prn @r)
          (System/exit (if (and (= 1 (:test @r)) (clojure.test/successful? @r)) 0 1))))' \
    "$root/test/bb_agent/rdd_journal_test.clj") || rc=$?
  printf '%s exit=%s\n' "$phase" "$rc"
  if [ "$phase" = baseline ]; then test "$rc" -eq 1; else test "$rc" -eq 0; fi
done
```

Focused suites (`bb-agent.rdd-journal-test`, `bb-agent.v1109-full-rdd-test`):

```sh
set -eu
d=$(mktemp -d "$PWD/.rdd-focus.XXXXXX")
trap 'rm -rf "$d"' EXIT
export HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" TMPDIR="$d"
bb -cp src:test -e '
  (do (System/setProperty "java.io.tmpdir" (System/getenv "TMPDIR"))
      (require (quote bb-agent.rdd-journal-test) (quote bb-agent.v1109-full-rdd-test))
      (let [r (clojure.test/run-tests (quote bb-agent.rdd-journal-test)
                                     (quote bb-agent.v1109-full-rdd-test))]
        (System/exit (if (clojure.test/successful? r) 0 1))))'
bb anti-slop src/bb_agent/repl.clj src/bb_agent/repl_ops.clj src/bb_agent/repl_session.clj src/bb_agent/tools.clj test/bb_agent/rdd_journal_test.clj
```

9 tests / 114 assertions, exit 0; scoped anti-slop score 0. The focused process emitted a recovered `:bb-agent.path-lock/release-path-lock` `NoSuchFieldException` with no failed assertions; this is a local diagnostic, not evidence of a live incident. No outbox seam is invoked. Independent release gates, publication, binary swap, and Telegram verification belong to the runner.
