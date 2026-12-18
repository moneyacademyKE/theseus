# ADR 0170 — Task-scoped taste recall (v1.168.0)

**Status:** Proposed · **Pillar:** Learning Taste

## Context and decision

A private preference such as “Use sentence case headings” may only apply when drafting release notes. The old packer either inferred recall from rubric terms or from rule text; making `release notes` a scoring term would change what gets rewarded in draft evaluation. Pinning the preference would inject it into every private turn.

Add `recall_terms` to `taste_profile` `record` and `revise`. Store up to eight normalized task words or phrases alongside the preference, not in its rubric. A nonempty list replaces inferred recall for that unpinned rule. Call `pack` to inspect the matched cues (`:reason :cue`, `:matches`); call `revise` with `[]` to restore inferred recall without replacing the rule or examples. An omitted field leaves cues alone. An explicit match ranks after pins and before inferred matches, within the existing pack budget. Shared turns still receive no learned-taste context.

This is one substantial capability, not a bundle: a learned preference can now be scoped to a task without changing its scoring, pinning it globally, or creating a second preference. The active private-turn prompt uses the same selection path that `taste_profile pack` exposes.

## Alternatives and comparison

| System / option | Mechanism | Benefit and tradeoff |
| --- | --- | --- |
| [OpenCrabs primary README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Always-loaded `USER.md`; main-session, on-demand `MEMORY.md` for lessons and corrections; separate hybrid keyword/vector memory search. | Search can recover loosely worded material, but indexing and ranking are more machinery than a deterministic per-preference switch. The document does not establish separate rubric and task-activation terms. |
| [OpenCode primary instructions](https://opencode.ai/docs/instructions.md) | Global and directory-scoped `AGENTS.md` files are loaded based on workspace location. | Easy to audit and useful for durable project conventions, but directory scope doesn't separate release-note drafting from other tasks in the same repo. |
| Do nothing | Use existing rubric or rule-text inference, or pin. | Zero new schema or matching work; no clean way to direct context to tasks described with different words from the rubric. |
| Explicit cues (recommended) | One optional field on existing records; reuse phrase matcher and packer. | Simple opt-in and inspectable selection; cue choice becomes the caller's responsibility. |

Generic cues and negated or quoted phrases can still trigger false positives; explicit cues can miss synonyms. Use specific phrases and inspect `pack` before relying on them. Up to eight local phrase checks replace inferred matching for a scoped rule, rather than adding a second retrieval pass. No network, index, or extra storage round trip; production latency was not measured. Explicit matches can displace inferred matches under contention; pins retain priority. No new dependencies, files in application state, fuzzy/semantic retrieval, automatic cue induction, rubric changes, or shared-session recall.

## Live triage

The supplied heal dry-run and doctor exited 0; runtime reported healthy with empty outbox and pending turns. Doctor warned on 41 goal workspaces (17 missing Git metadata, two watcher crashes, one split halt). The isolated `goal-health-graveyard-audit-and-doctor-test` reproduced the warning class and passed 7 assertions; it did not reproduce a current runtime breakage. Without live logs or state, we cannot date or attribute those findings, or tell whether the underlying incidents were transient. No live override.

## Release receipt

In an isolated persistent Babashka nREPL, invoked `taste_profile record/pack/score/revise` via `bb-agent.autonomy-wiring/tool-handlers` and checked the positive exemplar in `enrich-turn-context` with telemetry disabled and an explicit temporary outbox. Replayed the same probe on checkout baseline `1cf7ec49d619823584163395f6cfd2027e981050` and the candidate. Rule: `Use sentence case headings`; prefer `sentence case`, avoid `title case`; examples `Fix backup retries` / `Fix Backup Retries`; explicit cues `release notes`, `changelog entry`.

| Input / denominator | Baseline | Candidate |
| --- | --- | --- |
| Intended private queries: `Draft release notes`, `Write a changelog entry` | 0/2 recalled; 0 context characters | 2/2 recalled (`:cue`); 304 characters total |
| Distractors: `Explain sentence case`, `Compare title case fonts`, `Draft prerelease notes`, `Check the weather` | 2/4 false recalls; 304 characters total | 0/4 false recalls; 0 characters |
| Score inputs `sentence case`, `title case`, `release notes` | `[100 79 100]` | `[100 79 100]` |
| Revise to `incident recap`; pack old/new task | `:error`, neither recalled | `:ok`, only the new task recalled, same rule ID |
| Clear cues; pack `Explain sentence case` | `:error`; legacy match | `:ok`; restored legacy match |

Observed precision on the six-query fixture rose from 0/2 to 2/2; packed taste context stayed 304 characters overall (152 per match), moving from distractors to intended tasks. This is not a production estimate. The shared-turn control injected no taste context on either build.

### Regression commands

Existing registered namespace: `bb-agent.taste-test`. The test `explicit-taste-cues-control-private-recall-without-changing-scoring` is the executable replay. For the baseline, unpack `git archive 1cf7ec49d619823584163395f6cfd2027e981050` into a disposable directory and copy **only** the candidate's `test/bb_agent/taste_test.clj` into it. Run the first command in both trees and the second in the candidate. Set `HOME`, `USERPROFILE`, and `THESEUS_HOME` to a disposable home before starting each process; the test also binds a temporary outbox root.

```sh
bb -cp src:test:resources -e "(require '[clojure.test :as t] 'bb-agent.taste-test) (let [c (ref t/*initial-report-counters*)] (binding [t/*report-counters* c] (t/test-vars [#'bb-agent.taste-test/explicit-taste-cues-control-private-recall-without-changing-scoring])) (prn @c) (System/exit (cond (pos? (:error @c)) 2 (pos? (:fail @c)) 1 :else 0)))"
bb -cp src:test:resources -e "(require '[clojure.test :as t] 'bb-agent.taste-test) (let [{:keys [fail error]} (t/run-tests 'bb-agent.taste-test)] (System/exit (if (zero? (+ fail error)) 0 1)))"
```

Baseline exit 1: 9 passed, 15 failed, 0 errors, including empty selection for both intended queries. Candidate exit 0: 24/24 assertions for the same test; full focused suite exit 0, 11 tests / 133 assertions. Bare `bb lint` exited 0 (no errors or warnings). Bare `bb anti-slop` exited 1 in both the candidate and an isolated `git archive HEAD` baseline with identical reports (196 findings across 534 files). The scanner passes on the changed source and test files, but that does not substitute for the mandatory bare gate. Handoff is blocked by the inherited bare-gate failure; no suppressions or unrelated cleanup were added. The next checkpoint is to rerun the bare gate once the baseline is fixed, then continue the independent runner gates, publication, binary swap, and Telegram verification.

Reconciliation: the bare task could not reach the scanner in the current sandbox because Babashka's SQLite pod cache was inaccessible. From a disposable working directory, invoking `bb-agent.anti-slop/scan-paths` with an explicit classpath and only `src` and `test` confirmed the inherited failure without scanning Web Deck: both candidate and archive exited 1 with 193 identical findings across 534 files (27 critical, 118 high, 33 medium, 15 low; paths normalized to each tree). This is a diagnostic, not a substitute for the bare gate. The direct `bb-agent.test-roster/roster` check against the checkout found 312 assigned and registered namespaces, zero ghosts, and confirmed `bb-agent.taste-test` was registered. The isolated focused suite again passed 11 tests / 133 assertions.

Exact-gate replay: create a disposable directory inside the worktree with `mktemp -d "$PWD/.hourly-check.XXXXXXXX"`. Point `HOME`, `USERPROFILE`, `THESEUS_HOME`, `XDG_CACHE_HOME`, `TMPDIR`, and `THESEUS_OUTBOX_ROOT` at disposable locations under it. Unpack `git archive 1cf7ec49d619823584163395f6cfd2027e981050` there, run bare `bb anti-slop` from each tree root, and compare the captured output with `cmp`. With the temporary cache in the worktree, the pod startup failure did not recur. Both bare invocations completed their scans (534 files, 196 findings, exit 1); `cmp` exited 0. The earlier direct scan was diagnostic only. A repository-wide repair is outside the Taste release scope; do not weaken the gate or treat the scoped pass as a substitute.

Repair sizing: after the same disposable setup, use `bb -cp src -e '(require (quote [bb-agent.anti-slop :as a])) (let [b (filter #(#{:high :critical} (:severity %)) (:findings (a/scan-paths ["src" "test"])))] (prn (count b) (count (distinct (map :file b))) (frequencies (map :rule b))))'`. The untruncated diagnostics show 145 blockers across 68 files, all under `src` or `test`: 116 empty-catch, 22 hardcoded-secret, 5 merge-conflict, 1 stub-body, and 1 ellipsis-leak rule hits. These are scanner classifications, not confirmed defects or credential exposures. The bare report's score of 100 does not override its FAIL verdict or exit 1. Bare `bb test-roster` exited 0 with zero never-run and zero ghosts; the isolated Taste suite again passed 11 tests / 133 assertions. The runner's separate repair should triage the rule hits by class while preserving the gate, then rerun bare `bb anti-slop` before proceeding.

Active tool surface check: with the same disposable environment, bare `bb test:e2e:tool-advertisement` exited 0 (4 tests, 27 assertions, zero failures or errors) using the suite's canned provider replies and temporary outboxes. Bare `bb anti-slop` in that environment still exited 1 (`FAIL`, 534 files). The advertisement pass is independent evidence, not a waiver of the failed gate.

Provider wire check: using the same disposable roots plus `BABASHKA_PODS_DIR` under the temporary directory, run `bb test:e2e:provider-wire` (the registered `e2e.provider-wire-test` suite). It exited 0 with 9 tests, 48 assertions, zero failures and zero errors. Bare `bb anti-slop` in the same isolated setup reached the audit and still exited 1; the separate repair remains required.

Telegram E2E check: with the same disposable homes, outbox, cache, and pod directories, `bb test:e2e:telegram` exited 0 (76 tests, 386 assertions, zero failures or errors). This is an isolated test result, not a live check of the release binary. Bare `bb anti-slop` immediately afterward exited 1 (FAIL, 196 findings across 534 files), so the release stays blocked.
