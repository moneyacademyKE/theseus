# ADR 0182 — Explain taste recall decisions (v1.180.0)

## Decision

Add an on-demand recall report to the active `taste_profile` tool (`action: "explain", query: "build widget"`) and offline `bb taste explain 'build widget'`. This is one substantial Learning Taste feature: when a learned preference doesn't show up in a task, users can now distinguish a scope gate, no match, or a crowded context budget without editing the preference and rerunning an agent turn. The tool takes the same optional domain filter as `pack`; an optional `id` inspects one rule even beyond the 20 visible rows. Totals cover the full active, confidence-filtered domain; `omitted-count` counts rows beyond the display cap after the optional ID filter. No matching row for an ID means it was not in the considered set, not that it was over budget.

| System / checked primary source | Preference context | Inspection tradeoff |
|---|---|---|
| [OpenCrabs README, Brain System & 3-Tier Memory](https://github.com/opencrabs/opencrabs/blob/main/README.md#-brain-system--3-tier-memory) | Brain files provide standing guidance; tiered memory provides additional recall. | Editable guidance and documented memory tiers help locate the source; the README does not describe a per-rule packing report. |
| [OpenCode, Rules](https://opencode.ai/docs/rules/) | `AGENTS.md` supports project and global instructions; config can reference additional instruction files. | Files make instruction placement legible; the rules docs explain loading and precedence, not per-task preference selection. |
| Theseus candidate | Structured preferences with lexical evidence, scope gates and a fixed character budget. | A dry-run report shows match evidence and first blocking gate or budget outcome; no added prompt context. |

Doing nothing saves a small amount of implementation and keeps the tool menu shorter, but leaves users to infer omitted rules from the packed context and reconstruct the decision manually. Building another ranking engine or persisting traces would cost more and could drift from real recall; neither was built. The report reuses the actual ranking and packer, performs no writes, and does not echo the query, complete rules, or examples. It can disclose configured term labels to the caller, so it is not a redaction boundary. Scope gates report the first blocker (exclusion before a missing requirement), not every counterfactual. Lexical false positives already possible in `pack` remain possible; this explains a decision, not whether it was semantically right. The extra accounting and sorting run on demand; the 20-row cap bounds presentation, not work. No new dependency, durable state, or automatic context path. In one warmed disposable nREPL run (10 rules, 100 calls per action after 100 warm-up calls each), mean was 0.57 ms for `pack` and 0.43 ms for `explain`; this is a local smoke measurement, not a claim about large stores or a speedup.

## Release receipt

In persistent nREPL, the installed `taste_profile` handler on `build widget` went from **0/10 decisions** (`:error`, unknown action) to **10/10 correct against the fixture** (`:ok`: 5 packed, 2 over budget, 1 excluded, 1 missing required, 1 no match). The same pack was byte-for-byte unchanged at **764/900 characters** (5 selected of 7 eligible); the CLI emitted the same diagnosis. This is fixture decision agreement, not production recall precision. `bb-agent.taste-test/explain-recall-traces-the-wired-packer` failed on baseline (exit **1**, 1 test / 14 assertions, 10 failures, 0 errors) and passed on the candidate (exit **0**, 1 test / 14 assertions). The candidate suite passed (exit **0**, 14 tests / 200 assertions). Bare lint, roster, anti-slop, and empty-home CLI smoke exited **0**. Anti-slop passed at 100/100 and reported the touched taste namespace at 512 lines along with other advisory findings.

### Reproduce

Use the ten synthetic rules in `explain-recall-traces-the-wired-packer`: four 240-character pinned suffixes, one long pinned rule, and widget/import rules covering matched, excluded, missing-required and unmatched cases. With those rules seeded via `taste/record!` in a disposable persistent nREPL, evaluate:

```clojure
(require '[bb-agent.autonomy-wiring :as wiring] '[bb-agent.taste :as taste])
(def tool (get (wiring/tool-handlers) "taste_profile"))
(tool {:action "pack" :query "build widget"})
(tool {:action "explain" :query "build widget"})
(taste/-main "explain" "build widget")
```

For the isolated baseline comparison and focused suite, run from the candidate worktree. The classpath overlay reads only the supplied worktree's baseline and leaves the worktree source intact. There is no send seam in this fixture.

```sh
d=$(mktemp -d "$PWD/.taste-verify.XXXXXX") || exit
export HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d/theseus" TMPDIR="$d"
mkdir -p "$THESEUS_HOME" "$d/outbox" "$d/baseline/bb_agent"
for f in taste taste_recall tools; do
  git show "8ccd967:src/bb_agent/$f.clj" > "$d/baseline/bb_agent/$f.clj" || exit
done
probe='
(require (quote bb-agent.taste-test) (quote clojure.test))
(binding [clojure.test/*report-counters* (ref clojure.test/*initial-report-counters*)]
  (clojure.test/test-vars [(var bb-agent.taste-test/explain-recall-traces-the-wired-packer)])
  (let [r @clojure.test/*report-counters*]
    (System/exit (if (clojure.test/successful? r) 0 1))))'
bb --classpath "$d/baseline:src:test:resources" -e "$probe"  # expected exit 1
bb -e "$probe"  # expected exit 0
bb -e '(require (quote bb-agent.taste-test) (quote clojure.test))
(let [r (clojure.test/run-tests (quote bb-agent.taste-test))]
  (System/exit (if (clojure.test/successful? r) 0 1)))'
bb lint
bb test-roster
bb anti-slop
bb taste explain 'build widget'
rm -r "$d"
```

## Host friction

The host verified canonical `main` at `3be67f13`, with no occupied overlap paths. Its dry-run heal and doctor exited 0; runtime reported healthy v1.153.0 with no pending/dead outbox entries or pending turns. Doctor warned on 41 goal workspaces (17 missing git, 2 watcher crashes, 1 split halt). In a disposable goal directory, `gh/format-health` over `gh/audit-goals` reproduced all three warning shapes (1 each out of 1 workspace) using a non-git workspace, a synthetic halt bundle and a watcher error fixture. This confirms how the advisory can be emitted, not that the host's cases are transient or that an active goal failed. The actual host inputs were not available; no live paths or state were probed and no live override was taken.
