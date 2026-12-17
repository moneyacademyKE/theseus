# ADR 0166 — Revise learned taste in place (v1.164.0)

Pillar: Learning Taste. Status: accepted for the candidate.

## Decision

Use `taste_profile` action `revise` with an active rule `id` from `list`. Supply only fields to replace: `rule`, `prefer_terms`, `avoid_terms`, `good_example`, `bad_example`. Use empty term lists or an empty example string to clear the supplied field. This is one substantial workflow: correcting a persisted preference now updates its statement, scoring rubric and contrastive recall together without losing its ID, scope, pin or confidence. Previously record/forget could not do that in one operation. The action returns the revised rule for inspection.

| System | Documented workflow | Tradeoff |
| --- | --- | --- |
| [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Editable Markdown brain files, including `USER.md` and `MEMORY.md` | Easy to inspect in an editor; the documented file interface does not give this typed revision and scoring workflow. |
| [OpenCode rules docs](https://opencode.ai/docs/rules/) | Global/project `AGENTS.md` and configured instruction files | Convenient for repository policy; these instructions are not a per-rule taste rubric. |
| Theseus without revision | Record and forget separately | No new code, but correcting a remembered rule means rebuilding it and can temporarily leave competing guidance. |
| Recommended: typed in-place revision | Reuse the existing store, validation limits, scoring and private packer | One atomic store change; a renamed key must stay consistent with the stable rule ID, and conflicting edits must be rejected. |

Search returned HTTP 429 after its retry; both primary sources above were read directly. No new files in application state, dependencies, automatic intent inference, fuzzy revision matching, new UI or revision history. Revision can still cause false-positive recall when selected terms overlap unrelated work; the existing relevance and shared-session gates are unchanged. Exact ID and collision checks avoid silent replacement of neighboring rules. Writes use the existing atomic store mutation; changing rubric terms adds an in-memory scan of existing rules, not a network round trip. No real-world latency or precision claim from this small fixture.

## Evidence and regression ratchet

Persistent nREPL probe `taste-revision-probe` used `(get (bb-agent.autonomy-wiring/tool-handlers) "taste_profile")` in a disposable home. Reproduce its input with the registered test `bb-agent.taste-test/active-taste-revision-updates-scoring-and-private-recall`: record “Reply with bullets” (prose; prefer `bullets`, avoid `grid`; examples `- Shipped` / `[grid]`); revise to “Reply with a table” (prefer `table`, avoid `bullets`; examples `| Shipped |` / `- Shipped`).

| Fixture denominator | Pre-feature baseline | Candidate |
| --- | --- | --- |
| 1 revision, 1 rule | `:error`; old payload | `:ok`; same ID and count, revised payload |
| 3 scores: table, bullets, grid | 100, 100, 79 | 100, 79, 100 |
| 3 pack queries: format as table, format as bullets, weather forecast | 0, 123, 0 chars | 128, 128, 0 chars |
| 3 pack queries; relevant to the new contrast: first two | 0/2 relevant queries received the revised contrast | 2/2 received it; 0/1 distractors matched |

The regression also exercises the private turn path (table contrast present), shared turn (not injected), same-ID reinforcement after rekey, re-recording old text under a distinct ID, invalid revisions leaving the store unchanged, and clearing selected fields.

Run from the checkout with all homes isolated (the test sets `:outbox-root` for turn enrichment):

```sh
d=$(mktemp -d "$PWD/.taste-check.XXXXXX")
export TMPDIR="$d" HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d"
bb -cp src:test -e "(require 'bb-agent.taste-test) (let [r (clojure.test/run-tests 'bb-agent.taste-test)] (System/exit (if (clojure.test/successful? r) 0 1)))"
git show 3be67f13aa20fdd2990f601c306eca064064a72c:src/bb_agent/taste.clj > "$d/taste.clj"
bb -cp src:test -e "(load-file \"$d/taste.clj\") (require 'bb-agent.taste-test) (let [c (ref clojure.test/*initial-report-counters*)] (binding [clojure.test/*report-counters* c] (clojure.test/test-vars [#'bb-agent.taste-test/active-taste-revision-updates-scoring-and-private-recall])) (prn @c) (System/exit (if (clojure.test/successful? @c) 0 1)))"
```

Candidate: exit 0, 10 tests / 109 assertions. With unfixed source preloaded: exit 1, 1 test / 21 assertions, 10 failures / 0 errors; revision was unsupported, scoring and examples stayed stale, and private table recall was absent.

Host heal and doctor exited 0, runtime was healthy, and there were no pending/dead outbox entries or pending turns. Doctor's retired-goal workspace warning is a state audit, not evidence of a live code regression. The underlying workspace/log entries were not inspected; the warning's live causes and persistence are unverified. No live override.

### Repair-pass verification

The candidate's 548-line `taste.clj` failed both the anti-slop file ceiling and certification's LOC check. The latter cascaded into four assertions in the existing `bb-agent.chaos-certification-test/certification-audits-deps-loc-slop-chaos-and-scores-cleanly` regression (1 test / 6 assertions, 4 failures, 0 errors on the unfixed candidate). In a disposable-home nREPL, replay with `(cert/check-loc-ceiling cert/core-new-modules)` and the existing certification test var using `clojure.test/test-vars`. The repair extracts pure recall ranking and term matching, preserving store ownership and the active tool contract; both modules remain subject to the same checks (476 and 81 lines respectively). No gate, task, dependency, or release stamp changed.

- `bb anti-slop src/bb_agent/taste.clj src/bb_agent/taste_recall.clj src/bb_agent/tools.clj src/bb_agent/certification.clj test/bb_agent/taste_test.clj`: exit 0, score 0/100, zero findings across five files (host baseline: score 8, one finding across three files).
- nREPL `(clojure.test/run-tests 'bb-agent.chaos-certification-test 'bb-agent.taste-test)` after reloading the repaired namespaces: LOC check passed, 12 tests / 119 assertions, zero failures or errors, including both registered regression tests. The product absence check used the pre-feature source (`HEAD^` in the repair checkout), not the pre-repair candidate.
- Bare `bb test:bb-agent` in a disposable home on the repair pass: exit 1, 1,130 tests / 6,720 assertions, zero failures, three errors in `class-of-defect-rule-test` reading Brain documents absent from the disposable fixture. A fresh full-suite attempt reached the sandbox's 60-second command limit, exit 124; it did not establish a new suite result.
- Handoff replay: the active `taste_profile` handler still returned `:ok` for the bullets-to-table revision, the LOC check returned `:ok? true`, the explicit five-file anti-slop check scored 0/100 (exit 0), and the isolated nREPL rerun passed 12 tests / 119 assertions. Running `(clojure.test/run-tests 'bb-agent.class-of-defect-rule-test)` in the same disposable nREPL reproduced 4 tests / 7 assertions, 0 failures and 3 `FileNotFoundException`s for `brain/00-soul.md`, `brain/knowledge/class-of-defect-repair.md` and `brain/knowledge/code-standards.md`. The failing suite and `bb.edn` are unchanged from the pre-feature revision. The fixture was absent during that replay; no live files were read or synthetic policy documents substituted.
- The three missing-file errors also reproduced with the host-verified main revision's `class_of_defect_rule_test.clj` loaded via `git show` in a fresh disposable home (4 tests / 7 assertions, zero failures, three errors, exit 1). This compared test sources, not full builds.
- Step 5 passed after copying the three runner-supplied Brain documents into a fresh disposable `THESEUS_HOME` and running bare `bb test:bb-agent` with separate disposable `HOME` and `USERPROFILE`: **1,130 tests / 6,733 assertions, zero failures or errors, exit 0**. No gate or fixture expectations changed. The isolated product absence check (`git show 3be67f13aa20fdd2990f601c306eca064064a72c:src/bb_agent/taste.clj`, then `load-file` before `clojure.test/test-vars`) again failed 10 of 21 assertions, with zero errors and exit 1; the repaired Taste and certification suites passed 12 tests / 119 assertions, exit 0. The five-file anti-slop audit again scored 0 with no findings.
