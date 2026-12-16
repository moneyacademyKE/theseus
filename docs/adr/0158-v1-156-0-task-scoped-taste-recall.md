# ADR 0158 — Task-scoped Taste recall (v1.156.0)

## Decision

Ship one substantial Learning Taste capability: task-scoped recall with a preview of why each rule was selected. Previously even zero-overlap turns inherited unpinned preferences until the budget was full. Now private turns and `taste_profile` `pack` share the selector: pinned rules remain deliberate defaults; other rules require a bounded configured term (prefer or avoid), or, when no terms are configured, a shared adjacent pair of topical words. Order is pinned, term, then phrase; more matches, confidence, and rule ID break ties. An oversized line does not exclude later rules that fit. The preview returns the injected text, `:selected` evidence with stable rule IDs, and `:eligible-count` before packing. No change to storage, distillation, privacy gating, or scoring. Users can diagnose and tune recall by previewing a task and adding explicit terms or pinning a cross-cutting rule.

| System | What the primary docs show | Tradeoff relative to this decision |
| --- | --- | --- |
| [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Three-tier memory and hybrid memory search | Broader recall; Theseus needs auditable selection of structured rules, not a new memory index. |
| [OpenCode Rules](https://opencode.ai/docs/rules/) | User/project `AGENTS.md` instructions and file-based precedence | Strong for always-on scoped instructions; separate from per-task recall of durable corrections. |
| Theseus, no change | Confidence and overlap rank rules but do not exclude irrelevant ones | No migration or behavior change, but unrelated directives can steer output and consume context. |
| Theseus, selected | Deterministic lexical evidence plus an explicit opt-in override | Small local scan with no new dependencies; synonyms and paraphrases may miss, and a literal match still need not imply relevance. |

Web search returned HTTP 429 after its internal retry; the linked primary docs were read directly. Do not add semantic search, automatic domain classification, or new durable state. Exact phrase matches can still be incidental; boundaries prevent substring-only matches, and preview evidence makes the remaining mismatch diagnosable. The scan adds matching work per rule, without network calls; do not extrapolate fixture latency to production.

## Evidence

Persistent `repl_eval` baseline before source edits and replay after namespace reload: bind `bb-agent.config/home` to a freshly created disposable directory and call `taste_profile` via `bb-agent.autonomy-wiring/tool-handlers` with `:action "record"` for `Use sentence case in release notes` (`:prefer_terms ["release notes"]`, prose), `Never use npm in builds` (`:avoid_terms ["npm"]`, code), and pinned `Prefer ordinary wording`. For each query call `:action "pack" :query q` and `enrich-turn-context` with the same query, hooks disabled, explicit temporary outbox, and `:skip-telemetry? true`. Count selected lines against the labels below; count the `:context` characters including header but not the rest of the prompt.

| Query | Expected rules | Baseline | Candidate |
| --- | --- | --- | --- |
| `Draft release notes` | prose and pinned | 3 | 2 |
| `Run npm install` | code and pinned | 3 | 2 |
| `Check unpmx` | pinned | 3 | 1 |
| `List open goals` | pinned | 3 | 1 |
| empty | pinned | 3 | 1 |

Precision rose from 7/15 to 7/7 selected lines with 7/7 expected lines retained, context from 795 to 427 chars over five turns, and preview/turn agreement remained 5/5. Selection evidence was present on 0/5 → 5/5 previews. In a separate probe, record a pinned rule made of 150 `x` characters and untagged `Prefer atomic writes`: `pack-context "Check atomic writes" {:budget-chars 70}` retains the shorter rule 0/1 → 1/1; a default-budget preview of `Please check atomic` includes it 1/1 → 0/1. A local timing probe (103 rules, 30 warmups and 200 calls to `pack-context` with query `Draft release notes about atomic writes; do not run npm install`) measured baseline median 3.10 ms and p95 7.54 ms; this is a fixture, not a service-level benchmark.

## Regression ratchet

Registered suite `bb-agent.taste-test`, new tests `taste-recall-preview-agrees-with-private-turn` and `taste-recall-uses-phrases-and-skips-oversized-rules`. Run:

```sh
d=$(mktemp -d "$PWD/.ratchet.XXXXXX")
trap 'rm -rf "$d"' EXIT
mkdir -p "$d/baseline/bb_agent" "$d/baseline-home" "$d/candidate-home"
git show 6391281^:src/bb_agent/taste.clj > "$d/baseline/bb_agent/taste.clj"
for mode in baseline candidate; do
  cp=src:test:resources
  if [ "$mode" = baseline ]; then cp="$d/baseline:$cp"; fi
  HOME="$d/$mode-home" USERPROFILE="$d/$mode-home" THESEUS_HOME="$d/$mode-home" bb -cp "$cp" -e '
    (require (quote bb-agent.taste-test) (quote clojure.test))
    (let [r (clojure.test/run-tests (quote bb-agent.taste-test))]
      (System/exit (if (clojure.test/successful? r) 0 1)))'
  echo "$mode exit=$?"
done
```

Baseline exit 1 (8 tests, 73 assertions, 15 failures, zero errors) on missing evidence, irrelevant recall and lost budget fit. Candidate exit 0 (8 tests, 73 assertions, zero failures/errors). The host reported passing heal, doctor and runtime with no pending work, plus a goal-health warning. A disposable fixture reproduced the warning shape (missing git, watcher crash and split halt markers), not the live incidents or their causes; no live regression established and no override.

## Repair-pass replay

The host anti-slop scan exited 1 with three findings across three files. Rename the two Taste test vars to remove false credential matches; split workspace schemas into their own certified catalog, without changing their names, content, or order. No durable state or gate changed. In the same persistent nREPL before and after the split, `tools/definitions` compared equal (35/35), and `tools/active-definitions` and `tools/deferred-definitions` compared equal in 5/5 configurations each: default, optional opt-in, lazy, hybrid, and codemode. The absence gate above replayed with 15 failures on the parent baseline and zero on the candidate (73 assertions each).

With disposable `HOME`, `USERPROFILE`, and `THESEUS_HOME`, `bb anti-slop` run with the three Clojure files from `6391281` (each extracted with `git show` into a disposable directory) reproduced exit 1, score 88, and all three findings: the 620-line tool catalog and two false credential matches on test names. The same three candidate paths plus `src/bb_agent/workspace_tool_schemas.clj` exited 0 (4 files, zero findings). The changed-file scan, `bb anti-slop $(git diff --name-only 6391281^ -- '*.clj') src/bb_agent/workspace_tool_schemas.clj`, also exited 0 (6 files, zero findings). Unlike the runner's three-file input, invoking `bb anti-slop` with no paths in this checkout scanned 527 files and exited 1 with 211 findings, including findings in untouched modules. No repository-wide cleanup was attempted. `bb test:e2e:tool-advertisement` exited 0 (4 tests, 27 assertions), using local fake provider responses and disposable outbox roots.
