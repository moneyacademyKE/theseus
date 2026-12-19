# ADR 0184 — Continue bounded file reads without losing edit anchors (v1.182.0)

**Status:** Accepted for the candidate · **Pillar:** Agent Effectiveness

## Context and decision

`read_file` capped the first, range-less read, but its advice to pass a start line bypassed that cap. Both explicit ranges and the `offset`/`limit` aliases enter that same branch. Hashlines were applied after the initial cap, and batch reads dropped continuation hints. Finally, when the first line exceeded the cap, a clipped prefix counted as a complete line and could be presented as a hashline. Reading the remainder could then wrongly satisfy the session's read-before-write check.

Use one page builder after range normalization, for single reads and every batch entry. Cap returned **content per file** at 2,000 lines and 65,536 UTF-8 bytes including anchors. Return `pagination/next` as ready-to-use arguments, preserving an explicit end line and hashline mode. If a line cannot fit alone, return a valid UTF-8 preview without an anchor or coverage credit and point to the following line when it is in range. This is one substantial workflow improvement: an agent can traverse a large log or source file end to end without guessing the next range or abandoning safe anchor-based editing. No new dependency or durable state.

| Approach | Checked behavior | Takeaway |
|---|---|---|
| [OpenCrabs primary README](https://github.com/opencrabs/opencrabs/blob/main/README.md) | Tool table documents `hashline=true` reads feeding hash-anchored edits; directive index retrieves files on demand. | Preserve useful edit anchors and don't pass off a clipped line as editable. The checked README does not specify page-size semantics. |
| [OpenCode primary tools docs](https://opencode.ai/docs/tools/#read) | Numbered text pages, 2,000 lines and 50 KiB per page; individual lines shortened after 2,000 characters. | Predictable page size is useful; Theseus should not credit shortened text as read or issue an anchor for it. |
| Do nothing | No implementation cost; agents have to size ranges by hand, especially for dense text, and the existing false coverage remains. | Cheap for the code, costly for each long-file diagnosis. |
| Theseus shared pager | One size policy and explicit next arguments across all read shapes. | Small change at the tool seam; more calls for large explicit ranges, but smaller and predictable content per item. |

**Tradeoffs.** A line that only exceeds the cap after adding its anchor is also treated as a preview in hashline mode; an unanchored read may fit it. Partial lines intentionally do not count toward complete read coverage. Pagination is over the current file, not a snapshot; concurrent changes can shift line numbers, while existing hash/coverage checks still apply. Each request still reads the whole file under the existing input ceiling; smaller responses trade context size for repeat I/O and tool round trips, and no latency improvement is claimed. The cap excludes existing response metadata and is not a whole-batch budget. Deliberately not built: streaming, new snapshot storage, byte-offset edit anchors, automatic shell fallbacks, and more permissive read/write policy.

## Health and baseline

The supplied canonical observation was `main` at `61dd0ba97ea8a65b3dcdf53aae21e27ef45b66ad` with no occupied release paths. The supplied candidate baseline was `06f90f6`. Host heal and doctor exited 0, the runtime was healthy, and the pending/dead outbox and pending-turn counts were zero. The goal warning was 41 workspaces, 17 missing Git, two watcher crashes, one split halt. Running `doctor/check-goal-health` via persistent nREPL with `config/home` pointing at a disposable directory containing `goals/archived` reproduced the missing-Git warning class (one workspace, one missing Git). This is consistent with a workspace-state warning, not evidence that current execution is broken; watcher-crash and split-halt history and whether the host findings were transient could not be verified without live state. No pillar override.

## Release receipt

The persistent nREPL invoked `tool/handle-tool-request` with tool `read_file`, disposable workspace, temp outbox, and synthetic input. On one 6,500-line `line-%04d` fixture, the read starting at line 2001 went from 4,500 lines to 2,000; the same hashed batch item went from 94,499 to 41,999 content bytes. The candidate's four plain pages reconstructed 6,500/6,500 lines in order. On a two-line fixture with a 70,000-character first line, the first hashed reply went from advertising an anchor on a clipped prefix to returning a preview without an anchor; reading line 2 went from incorrectly crediting a full read to not crediting it. The regression suite also checks the UTF-8 boundary with 22,000 euro signs (65,535 valid bytes of preview), the retained explicit end line, and end-of-range stop. Isolated baseline: both new tests failed, 11 assertion failures and no errors (exit 1); candidate: both passed, 16 assertions (exit 0). Focused suites: 7 tests / 71 assertions, 0 failures and 0 errors (exit 0). `bb lint`: 0 errors and 0 warnings (exit 0). The adjacent focused suite logged a recovered `release-path-lock` exception; no assertion failed and no lock code was changed.

### Reproduce

For the REPL replay, call `tool/handle-tool-request` with `{:tool/name "read_file" :tool/args args}` and config `{:cwd tmp :session/id sid :approval/mode :auto-all :hooks/enabled? false :repl/enforce false :outbox-root (str tmp "/outbox")}`. Use a fresh session and files in `tmp`. Write the numbered fixture with `(str/join "\n" (map #(format "line-%04d" %) (range 1 6501)))`; compare `{:path big}`, `{:path big :start_line 2001}`, and `{:paths [{:path big :start_line 2001 :hashlines true}]}`. Write `(str (apply str (repeat 70000 "x")) "\ntail")` and read it with `{:path dense :hashlines true}` then `{:path dense :start_line 2}`; inspect `bb-agent.tool.file/was-fully-read?` after both reads.

For the absence gate, use `git archive 06f90f6 | tar -xf - -C "$base"` into a disposable directory, then copy just `test/bb_agent/v156_read_pagination_and_bom_taint_test.clj` from the candidate into the corresponding baseline test path. In each tree, use a separate empty temp directory `$h` for the environment below. These are the same test vars in both trees:

```sh
env THESEUS_HOME="$h" HOME="$h" USERPROFILE="$h" TMPDIR="$h" bb -e '
(require (quote [clojure.test :as t])
         (quote [bb-agent.v156-read-pagination-and-bom-taint-test :as p]))
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [(var p/read-file-continuations-keep-complete-lines-and-anchors-bounded)
                (var p/oversized-line-preview-never-grants-a-complete-read)])
  (let [r @t/*report-counters*]
    (prn r)
    (System/exit (if (t/successful? r) 0 1))))'
```

For focused verification, in the candidate use the same environment wrapper with a fresh `$h`:

```sh
env THESEUS_HOME="$h" HOME="$h" USERPROFILE="$h" TMPDIR="$h" bb -e '
(require (quote [clojure.test :as t])
         (quote bb-agent.v156-read-pagination-and-bom-taint-test)
         (quote bb-agent.v172-regression-audit-fixes-test))
(let [r (t/run-tests (quote bb-agent.v156-read-pagination-and-bom-taint-test)
                     (quote bb-agent.v172-regression-audit-fixes-test))]
  (System/exit (if (t/successful? r) 0 1)))'
```
