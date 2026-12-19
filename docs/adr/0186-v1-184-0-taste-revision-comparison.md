# ADR 0186 — Compare a Taste revision before saving (v1.184.0)

**Status:** Accepted for the v1.184.0 candidate · **Pillar:** Learning Taste

## Decision

Add `compare` to the active `taste_profile` tool. It accepts the same editable fields and rule ID as `revise`, plus 1–8 representative task queries (up to 2,000 characters each) and an optional pack domain filter. Compare takes one store snapshot, applies the existing revision validation to an in-memory draft, then runs both states through the production packer with the default budget. Each row gives the 1-based query index, target inclusion, eligible and packed counts, context characters, and how many packed rules enter or leave. The result does not repeat query or rule text. It neither saves nor auto-applies a revision. An explicit `revise` is still required.

This is one substantial workflow feature: an operator can see whether a correction keeps the intended hit, removes unwanted hits, or crowds out other preferences **before** changing durable memory. `explain` can diagnose current state one task at a time but cannot answer that counterfactual; editing and reverting the live profile is not equivalent.

```edn
{:action "compare", :id "<active rule ID>",
 :queries ["build widget" "build widget quotation" "build dashboard"],
 :require_terms ["widget"], :exclude_terms ["quotation"]}
```

## Comparison and tradeoffs

| System | Checked primary evidence | Takeaway |
| --- | --- | --- |
| [OpenCrabs](https://github.com/opencrabs/opencrabs/blob/main/README.md) | Its [dated retrieval evaluation](https://github.com/opencrabs/opencrabs/blob/main/src/eval/results/memory-retrieval-2026-08-12.md) tests five phrasings and reports both hits and payload; irrelevant results had led to duplicate rules. | Show matched inputs and context cost together. Our seam tests a draft rule, not a semantic index or corpus route. |
| [OpenCode](https://opencode.ai/docs/rules/) | Rules docs describe `AGENTS.md`, file precedence, and additional `instructions` files. | Leave instructions inspectable and operator-owned; static inclusion and precedence are not a dry-run of learned recall. |
| Theseus, unchanged | `taste_profile explain` traces existing packing; `revise` commits immediately. | No new code or latency, but the operator must infer effects or change durable state to check them. |
| Theseus, proposed | One snapshot, shared revision and packing logic, explicit paired queries. | At most 16 packing passes per explicit request, one store read, no per-turn cost. Large profiles can still make explicit comparisons slower; no latency benchmark or production distribution is claimed. |

Recommendation: use the bounded comparison with both expected hits and expected misses. False positives are still possible on queries not sampled; same-size replacement can hide the benefit if only character count is examined. Results describe one snapshot and can go stale before saving. Deliberately not built: draft persistence, automatic edits, semantic retrieval, new dependencies, relevance labeling by the model, or scoring changes.

## Release receipt

Persistent nREPL, via `(get (wiring/tool-handlers) "taste_profile")`, seeded one widget preference (confidence 0.99) and four build fillers (0.8); see `compare-taste-revision-before-saving` for the exact fixture. The EDN input above returned unknown action before and `:ok` with 3/3 rows after. Existing `pack` versus the proposed revision:

| Query | Expected target | Before → draft | Context characters |
| --- | --- | --- | --- |
| `build widget` | yes | yes → yes | 884 → 884 |
| `build widget quotation` | no | yes → no | 884 → 884 |
| `build dashboard` | no | no → no | 884 → 884 |

Target precision on this fixture went from 1/2 to 1/1; recall stayed 1/1; false positives went from 1/2 to 0/2 negative queries. Total context stayed 2,652 characters over three queries; one filler replaced the unwanted rule. The store was unchanged by compare. Explicitly saving the same patch and rerunning `pack` matched all three draft rows.

For the nREPL replay, require `[bb-agent.autonomy-wiring :as wiring]` and `[bb-agent.taste :as taste]`, seed the test's `taste/record!` calls with a disposable `config/home`, and call the handler above with the EDN input (using the recorded ID). Replay `{:action "pack" :query q}` for each query. For the deterministic ratchet, use a fresh disposable `THESEUS_HOME`, `HOME`, and `USERPROFILE` and run:

```sh
bb -cp src:test:resources -e "(require '[clojure.test :as t] 'bb-agent.taste-test) (let [{:keys [fail error]} (t/run-tests 'bb-agent.taste-test)] (System/exit (if (zero? (+ fail error)) 0 1)))"
```

Taste suite: 15 tests / 218 assertions, exit 0. An additional absence check ran only `bb-agent.taste-test/compare-taste-revision-before-saving` with `clojure.test/test-vars` and bound report counters, prepending a temporary classpath with `git show HEAD:src/bb_agent/{taste,taste_recall,tools}.clj` (one `git show` per file) from candidate baseline `8366d83`. It exited 1: 14 failures, including unknown action instead of `:ok`, and no errors. The taste source LOC and anti-slop guard passed. With the same disposable environment, `bb lint` reported zero errors and warnings. The focused chaos certification suite (which disables the web graph check) also passed: 3 tests / 13 assertions, exit 0.

```sh
bb -e "(require '[clojure.test :as t] 'bb-agent.chaos-certification-test) (let [{:keys [fail error]} (t/run-tests 'bb-agent.chaos-certification-test)] (System/exit (if (zero? (+ fail error)) 0 1)))"
```

Host reported healthy runtime, clean heal dry-run, and no outbox or pending-turn backlog. A synthetic archived goal workspace replicated missing Git, watcher-error and split-halt warning shapes, not the host's specific counts or histories. No live regression was confirmed, and the goal warning was left untouched. No live paths or services were inspected.
