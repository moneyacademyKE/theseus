# ADR 0162 — Recall preferred and avoided examples together (v1.160.0)

Pillar: Learning Taste. Decision: include stored examples in task-scoped recall.

## Why this qualifies

A private turn could recall “use sentence case in release notes,” but it saw neither the phrasing the user approved nor the style they rejected. Users could already teach both with `taste_profile record`, but had to repeat them in the prompt for the agent to see them. This release makes that teaching workflow usable on later turns: the agent gets labeled examples alongside the matching rule, and `taste_profile pack` shows exactly what that turn would receive. This is one substantial capability, not separate credit for positive examples, negative examples, or preview.

## Comparison

| System | How learned guidance reaches a turn | Tradeoff for this workflow |
| --- | --- | --- |
| [OpenCrabs README, Brain Files](https://github.com/opencrabs/opencrabs/blob/main/README.md#brain-files) | `USER.md` is always loaded; `MEMORY.md` holds corrections and lessons and is retrieved on demand in the main session, not in shared/group chats. | Separates persistent identity from learned memory; file-level retrieval is not a per-rule contrastive preview. |
| [OpenCode Rules](https://opencode.ai/docs/rules/) | Adds global/project instructions from `AGENTS.md`; configuration can include additional instruction files. Its docs recommend referencing external files selectively to avoid unnecessary context. | Inspectable, editable repo guidance; the documented workflow does not match individual learned examples to a user prompt. |
| Theseus | The existing ranker picks rules. Only then does the shared packer attach up to one preferred and one avoided example to each selected rule. | More actionable than the rule alone; examples can be omitted if the rule budget leaves insufficient room. |

Search returned HTTP 429 after retry; the OpenCrabs README and OpenCode Rules page were read directly over bounded, unauthenticated HTTPS. The table describes those docs, not a feature audit or benchmark of the peers.

## Decision and tradeoffs

Keep the existing match, confidence, ranking, pinning and rule-selection behavior. Reserve room for every selected rule first, then spend only the remaining character budget on whole contrasts in rank order. If both sides exist, omit both rather than sending the rejected example without its preferred counterpart. Quote and label each rendered value so an embedded newline cannot create a new rule line. Examples do not improve a rule's retrieval score. The existing shared-turn exclusion still applies to automatic injection; this change does not alter tool access policy.

Doing nothing costs no extra prompt space but leaves saved examples unused at the point where the agent needs them. Injecting every example or matching example text independently would consume more context and widen false-positive exposure. The additional work here is rendering at most two examples per selected rule, without a new file read, model call or dependency. We did not benchmark latency or model output quality; extra prompt characters may still cost tokens and time. A false-positive rule match can now carry a misleading example too, particularly for pinned rules. The fixture measures retrieval precision, not production precision. No schema changes, new storage, embeddings, scoring changes or full example-history injection.

## Verification receipt

Host: heal dry-run and doctor exit 0; runtime healthy with empty outbox and no pending turns. Doctor reported archived goal workspace findings. In disposable nREPL, `bb-agent.goal.health/audit-goals` on one synthetic directory with no git metadata, `watch.err` containing `ExceptionInfo`, and `logs/halt-bundle.edn` without a halt marker reproduced all three categories (one each). This reproduces the diagnostic shape, not the live counts or causes; no live regression or override was verified. Host verified main `3be67f13aa20fdd2990f601c306eca064064a72c` and no occupied release paths; matched code baseline was supplied checkout `39fd4a2a671fbbd776273d1e245ea73b5ec7d463`.

**Matched nREPL probe, before editing and after reload.** Start `bb -cp src:test:resources nrepl-server 0` with disposable `HOME`, `USERPROFILE` and `THESEUS_HOME`; connect `repl_eval` to the temporary port. The deterministic probe is preserved as `private-taste-recall-applies-contrastive-examples` in `test/bb_agent/taste_test.clj`. It records two rules via the registered `taste_profile` handler. The release-notes rule has `Fix backup retries` and `Backup Retry Fix!!!`; the invoice rule has `Send invoice now` and `INVOICE PLEASE`. The probe queries `Draft release notes` through the tool's `pack` action and through `bb-agent.autonomy-wiring/enrich-turn-context` with telemetry disabled and a disposable `:outbox-root`. It also checks `Check build status`, a shared turn with the matching query, and `taste/pack-context` with an 80-character budget.

| Input / denominator | Baseline | Candidate |
| --- | --- | --- |
| Matching private turn, 2 relevant examples | 0/2 | 2/2 |
| Matching preview, 2 relevant examples | 0/2 | 2/2; same block as private turn |
| Invoice examples in matching private turn, 2 irrelevant examples | 0/2 | 0/2 (fixture precision 2/2 emitted, versus undefined with none emitted) |
| Unrelated private turn and matching shared turn, 4 stored examples per turn | 0/4 each | 0/4 each |
| Matching preview, 1 selected rule | 76 chars | 161 chars (+85) |
| Matching pack under an 80-character budget, 1 selected rule | 76 chars | 76 chars; neither example inserted |

**Commit-time ratchet.** Run from the supplied checkout. Set a fresh temporary home for each invocation; the test sets a temporary `:outbox-root` and makes no external sends. For nREPL replay of the saved probe, run `(require 'bb-agent.taste-test :reload)` then `(clojure.test/test-var #'bb-agent.taste-test/private-taste-recall-applies-contrastive-examples)` after reloading `bb-agent.taste` and `bb-agent.autonomy-wiring` in that order.

```sh
# First run with the baseline source loaded before requiring the test suite.
d=$(mktemp -d)
git show 39fd4a2a:src/bb_agent/taste.clj > "$d/taste.clj"
probe='(when-let [f (System/getenv "BASELINE_TASTE")] (load-file f))
(require (quote bb-agent.taste-test) (quote [clojure.test :as t]))
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [(resolve (symbol "bb-agent.taste-test/private-taste-recall-applies-contrastive-examples"))])
  (prn @t/*report-counters*)
  (System/exit (if (t/successful? @t/*report-counters*) 0 1)))'
HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" BASELINE_TASTE="$d/taste.clj" bb -cp src:test:resources -e "$probe"

# Same test on candidate, then the focused registered suite in another fresh home.
d=$(mktemp -d)
HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" bb -cp src:test:resources -e "$probe"
d=$(mktemp -d)
HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" bb -cp src:test:resources -e \
  "(require 'bb-agent.taste-test '[clojure.test :as t]) (System/exit (if (t/successful? (t/run-tests 'bb-agent.taste-test)) 0 1))"
```

Baseline: 1 test, 12 passes, 3 failures for the missing labeled examples and unchanged context length, zero errors, exit 1. Candidate: 1 test, 15 passes, zero failures/errors, exit 0. Focused suite: 9 tests, 88 assertions, zero failures/errors, exit 0. Focused lint and anti-slop both exited 0 with zero findings; `bb test-roster` exited 0 with no never-run or ghost suites. Release-wide gates and certification belong to the runner.
