# ADR 0178 — Grade drafts against task-relevant preferences (v1.176.0)

## Decision

Add one substantial Learning Taste capability: grade a draft against the learned preferences that govern its **original task**, rather than the entire profile. Operators can use `bb -m bb-agent.taste score-for 'Draft incident report' 'hype and slang'`; agents pass `query` and `text` separately to `taste_profile` with `action: score`. The report names eligible rules and why they matched, and explicitly returns no score when none apply. Blank queries are errors; omit the query for the existing full-profile rubric.

This closes the draft–feedback loop for the conditional preferences introduced in ADR 0174: an operator can now check a single artifact without interpreting irrelevant penalty entries or manually reconstructing the rubric. The CLI and tool are two entrances to the same feature, not two outcomes.

## Comparison and tradeoffs

| System | Checked primary evidence | Relevance to this decision |
|---|---|---|
| OpenCrabs | [README, brain files](https://github.com/opencrabs/opencrabs/blob/main/README.md) lists editable brain files including `MEMORY.md` for long-term memory. | Durable, inspectable guidance is useful; a memory document alone is not a task rubric report. |
| OpenCode | [Rules documentation](https://opencode.ai/docs/rules/) documents project and global `AGENTS.md` plus additional instructions from `opencode.json`. | Explicit instruction scope is useful; here scope follows the original task and learned rule conditions rather than file placement. |
| Theseus before | ADR 0174 and the existing `pack`/`score` surfaces. | Recall respects task conditions, but rubric grading ignores them. Doing nothing costs no code and leaves operators manually filtering penalties. |
| Theseus after | Share recall eligibility with opt-in rubric scoring; pack only after eligibility for prompt injection. | Modest shared code, no new store or dependency. The prompt budget cannot hide a rule from grading. |

Lexical cues can still produce false positives (for example a negated cue) or miss paraphrases; evidence is inspectable, not semantic proof. Scoped scoring adds the existing local recall scan and sort plus evidence serialization to file-backed scoring; no model call or network round trip. No production latency claim. No semantic matcher, automatic grading on every turn, policy enforcement, or migration. Prompt injection keeps the same budget and format.

## Release receipt

- Persistent nREPL: seed two preferences in a temporary `config/home`: pinned `Avoid hype in release notes` (avoid `hype`, require `release notes`, exclude `quotation`) and `Avoid slang in incident reports` (avoid `slang`, cue `incident report`). Call `((get (wiring/tool-handlers) "taste_profile") {:action "score" :query task :text "hype and slang"})`. For `Draft release notes`, `Draft release notes with quotation`, `Draft incident report`, `Draft onboarding guide`, respectively: checked rules **2/2/2/2 → 1/0/1/0**. Labeled violation precision **2/8 → 2/2**, retaining both relevant violations (2/2); unmatched tasks now abstain (2/2). No model-quality generalization from this fixture. Existing `pack` context remained **67/0/75/0 characters** (no additional injected context). CLI `score-for` went from listing the profile to returning a task rubric (one CLI probe); unscoped still checks both rules.
- Regression: `bb-agent.taste-test/task-scoped-rubric-grades-only-eligible-preferences`. With the three home variables and `TMPDIR` set to a disposable worktree temp directory, use `bb -cp src:test -e` to require `bb-agent.taste-test`, call `clojure.test/run-tests` on that namespace, and exit using `clojure.test/successful?`: exit **0**, 13 tests, 186 assertions. For the absence gate, write the two pre-change taste source files with `git show HEAD:<path>` under `$d/baseline/bb_agent/`, then use `bb -cp "$d/baseline:src:test"` with the same require and `clojure.test/test-vars` on that single var (bind `*report-counters*` and exit 1 on failure): exit **1**, 23/31 assertions failed, zero errors; e.g. release notes graded both rules and emitted irrelevant `slang`. No seam under test takes an outbox root or sends messages.
- Health: host heal and doctor exited 0 and runtime was healthy with no pending/dead outbox or pending turns. The goal warning is archival workspace telemetry; a disposable fixture reproduced the warning class while an empty home returned `:ok`. The exact historical watcher crashes and split halt were not replayed; no live state inspected and no live override claimed.
