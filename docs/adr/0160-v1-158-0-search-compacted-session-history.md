# ADR 0160 — Find verbatim dialogue after compaction (v1.158.0)

Pillar: Agent Effectiveness. Decision: extend the existing approved `read_session_turns` tool with a literal, case-insensitive `query` and optional inclusive `from`/`to` bounds. Search the current session's stored user/assistant text in turn order. A page exposes original indexes and `next-from`; repeat the query with that value as `from`. Exact range reads are unchanged. The compaction reminder points to search, paging, and discovery in deferred tool modes. Oversized pages use the existing ACI offload, including a readable file path in the preview.

This is one substantial feature, not a bundle: after compaction, the assistant can recover original wording, decisions, or identifiers even when it does not know their turn numbers. Previously it could only guess ranges. Validation, paging, discovery, and offload make that same capability usable; they are not separate outcomes.

| Primary reference | Comparable workflow | Takeaway |
| --- | --- | --- |
| [OpenCrabs README](https://github.com/opencrabs/opencrabs/blob/main/README.md) | Session history and memory in a persistent agent harness | Recovery is part of the ongoing agent workflow; reuse the current session rather than introduce a separate store. |
| [OpenCode CLI docs](https://opencode.ai/docs/cli/) | Session selection/resume and session export | Session continuity and transcript access are useful, but exporting a session is not the same as recovering a relevant passage during a turn. |
| Theseus before | Exact ranges by known index | Doing nothing preserves a small API but leaves agents guessing after compaction. |
| Theseus candidate | Literal search and a bounded page of verbatim dialogue | Small change to an existing approved tool; repeated calls trade extra round trips for bounded context. |

No new index, persisted format, dependency, fuzzy ranking, cross-session search, or approval bypass. Literal substring search avoids regex interpretation (`parser.v2` is not `parserXv2`); common terms can still yield irrelevant hits, and paraphrases do not match. This is a linear scan over loaded history, not a latency improvement. Output is bounded but history loading and filtering still cost time on large sessions; no live latency benchmark was attempted.

## Release receipt

- In persistent nREPL, approved calls through `tool/handle-tool-request` went from 7/7 query requests rejected to successful literal lookup: `parser.v2` → `[14 21]`, assistant text `result 21` → `[21]`, `parserXv2` → `[]`, and uppercase `PARSER.V2` from 15 → `[21]`. The `result` fixture returned 0/25 → 25/25 turns in three pages, with cursors 10, 20, then none; exact range returned its requested turn 1/1 on both. Five malformed query/range requests returned explicit validation errors. A `find-me` turn with 25,000 filler characters and a tail marker returned one match in a preview of at most 20,000 characters, with the full dialogue recoverable from the offload. Tool schema verified in 4/4 configurations (direct eager; discovery in lazy, hybrid and CodeMode); reminder now explains continuation and discovery.
- Registered ratchets: `approved-session-history-search-recovers-compacted-dialogue`, `history-search-validates-and-offloads-without-losing-the-tail`, and `compaction-guides-history-search-across-tool-modes`. On the old handler, the first test failed six search assertions while the exact-range assertion passed (1 test, 7 assertions, no errors; exit 1). The same test passes on the candidate, along with focused compaction and lossless-offload suites (exit 0). `bb test:e2e:tool-advertisement`: 4 tests, 27 assertions, exit 0.
- Host heal and doctor exited 0; runtime healthy with zero pending turns and pending/dead outbox entries. Goal-health warning categories were reproduced only with synthetic fixtures; no live regression confirmed or used to override the pillar. No live logs or state inspected.

### Repair replay

The runner's anti-slop audit exited 1 (score 64, five findings on five files). It flagged two oversized files, a placeholder-shaped assertion, a swallowed cleanup error and an overlong edit function. The repair separates history budgeting and file read/edit/search internals behind their existing callers, makes the compaction assertion an explicit invariant and reports temporary-file cleanup failure without masking the primary outcome. No gate, dependency or suppression changed. With the disposable environment below, `bb anti-slop $(git diff --name-only HEAD^ -- '*.clj') $(git ls-files -o --exclude-standard -- '*.clj')` audited 11 files: score 0, zero findings, exit 0.

In persistent nREPL, `over-budget-history-is-compacted` exposed a test measurement mismatch: the assertion counted the separately injected grounding note on the wire but did not count it in the uncompressed reference. It also reproduced with the previous compression implementation. The test now compares only dialogue on both sides, retaining the compaction marker, verbatim tail and strict shrink assertions. Replaying it together with the three history ratchets via `clojure.test/test-vars` passed 4 tests / 29 assertions. The isolated range-only handler from `995b412` still fails the same six search assertions (exit 1; the exact-range assertion passes); the candidate's focused suites pass 8 tests / 78 assertions (exit 0).

Additional disposable replays, all exit 0: `bb lint` (zero errors/warnings), `bb test-roster` (zero never-run/ghost), `bb test:e2e:compression` (11 tests / 59 assertions), `bb test:e2e:history` (4 / 9), `bb test:e2e:tools` (18 / 133), and `bb test:e2e:tool-advertisement` (4 / 27).

### Reproduce

From the candidate checkout, in a shell (the tests also use disposable fixture homes and explicit outbox roots for the history requests):

```sh
d=$(mktemp -d "$PWD/.v1158-test.XXXXXX") || exit
trap 'rm -rf "$d"' EXIT
export HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" TMPDIR="$d"
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.compaction-effectiveness-test) (quote bb-agent.v198-lossless-truncation-offload-test)) (let [{:keys [fail error]} (t/run-tests (quote bb-agent.compaction-effectiveness-test) (quote bb-agent.v198-lossless-truncation-offload-test))] (System/exit (if (zero? (+ fail error)) 0 1)))'
bb test:e2e:tool-advertisement
```

To isolate the range-only implementation without editing candidate files, in the same disposable environment:

```sh
git show 995b412:src/bb_agent/tool/file.clj > "$d/file.clj"
BASE_FILE="$d/file.clj" bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.compaction-effectiveness-test)) (load-file (System/getenv "BASE_FILE")) (require (quote bb-agent.tool) :reload) (let [v (resolve (symbol "bb-agent.compaction-effectiveness-test/approved-session-history-search-recovers-compacted-dialogue"))] (binding [t/*report-counters* (ref t/*initial-report-counters*)] (t/test-vars [v]) (println @t/*report-counters*) (System/exit (if (zero? (+ (:fail @t/*report-counters*) (:error @t/*report-counters*))) 0 1))))'
```
