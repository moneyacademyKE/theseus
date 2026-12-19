# ADR 0189 — Preview the actual edit before writing (v1.186.0)

**Decision:** Add an opt-in `edit_file` preview to the existing Agent Effectiveness workflow. This is one substantial capability, not a bundle: agents and operators can now ask the real edit engine what a proposed change would do, review the returned excerpt or correct a rejected edit, and then submit the same edit without `preview` to apply. Previously, exercising the actual engine meant committing the transformation to disk.

## Comparison

| Harness | Checked mechanism | Takeaway |
| --- | --- | --- |
| [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) | Per-session tool state, separate background-session approval behavior, and tool-loop recovery. | Tool isolation and recovery matter, but neither gives an agent an explicit preview of the same transformation it will later ask to apply. We did not copy auto-approval. |
| [OpenCode README](https://raw.githubusercontent.com/anomalyco/opencode/dev/README.md) and [permissions](https://opencode.ai/docs/permissions.md) | `plan` is read-only by default for file edits; `edit` permissions cover file modification tools and can be set to `ask`. | Separate review from mutation without requiring a different agent mode or weakening permission checks. |
| Theseus | `preview: true` through the existing edit tool schema and dispatcher. | Run the same transform and validation, return a bounded before/after excerpt, and leave the target unchanged. Omit the flag to apply and optionally verify. |

## Tradeoffs and limits

Doing nothing keeps the edit tool simpler, but leaves trial edits, manually constructed diffs that can disagree with fuzzy matching, or temporary copies that may not exercise the same validation. Sharing the transformation avoids a second implementation. Preview still needs ordinary tool approval and runs the existing path, stale-read, size, no-op, syntax, and protection-tier checks. It does not snapshot targets, write, run `verify_cmd`, or trigger a reload. Applying is a fresh request, not a reservation: the file can change between calls and preview success does not predict runtime or verification success. Existing content anchors and stale-read checks still apply. The excerpt strips common leading and trailing lines and reports the span and truncation; it is not a multi-hunk patch and a clipped excerpt can omit a later change. Do not treat a clipped excerpt as a complete review. The output is limited to 2,000 characters per side, not a token budget. Preview adds an extra tool call and repeats file reading, parsing, and transformation; excerpt computation scans the bounded file and is not a latency benchmark. No apply token, new approval mode, persistent diff store, external diff process, dependency, or Web Deck work.

## Live observations

Runner receipts: heal and doctor both exited 0; runtime health was OK on v1.180.0 with zero pending or dead outbox entries and zero pending turns. The one dry-run stale lock and the doctor warning about goal workspaces (17 missing Git, two watcher crashes, one split halt) were not established as active regressions; the receipts do not include a failed input or a current failure to replay. No inspection of live logs or state. The assigned pillar stands. Focused tests printed recovered path-lock release and knowledge digest diagnostics; the suites passed, and these are not evidence of live failure.

## Release receipt

- `edit-preview-validates-without-writing-or-verifying`: one two-edit batch through `handle-tool-request`, followed by the identical apply against `title\n  mode=old\nfooter\n` with a stubbed verifier. Baseline: 0/1 previews preserved the target, 0/1 returned a diff, 1/1 invoked verification early, and 0/1 subsequent applies succeeded (exit 1; 6 failures in 9 assertions). Candidate: 1/1 preserved the target, 1/1 returned the exact two-line excerpt, 0/1 invoked verification early, and 1/1 subsequent applies succeeded with exactly one verification (exit 0; 9/9 assertions).
- `edit-preview-bounds-excerpts-and-does-not-snapshot`: candidate checks one failed batch (zero-based failing index 1; unchanged bytes) and one valid range preview on a strict `brain/` fixture (2,100 characters → 2,000-character before excerpt, truncation reported, zero backup files, unchanged bytes).
- `bb -cp src:test:resources -e "$focused"` ran `bb-agent.surgical-io-test`, `bb-agent.knowledge-test`, and `bb-agent.v170-edit-noop-and-sse-cap-test`: 69 tests, 456 assertions, zero failures/errors, exit 0. `bb lint`: exit 0, zero errors/warnings.

### Reproduce

In persistent nREPL the initial `edit-preview-probe` used the approved dispatcher on an exact replacement with `verify_cmd`: the unimplemented flag wrote the file and invoked verification on the first call, then the same apply failed to find `old_text`. After implementation the active dispatcher was replayed; the registered workflow test below checks the complete preview-then-apply sequence with a two-edit batch. Use the same test var on both source trees; the `git show` overlay keeps the candidate tests intact and leaves checkout files untouched.

```sh
D=$(mktemp -d "$PWD/.v1186-test.XXXXXXXX")
trap 'rm -rf "$D"' EXIT
mkdir -p "$D/home" "$D/tmp"
export THESEUS_HOME="$D/home" HOME="$D/home" USERPROFILE="$D/home" TMPDIR="$D/tmp"
for p in src/bb_agent/knowledge.clj src/bb_agent/tool/file_edit.clj src/bb_agent/workspace_tool_schemas.clj; do
  mkdir -p "$D/base/$(dirname "$p")"
  git show "31245bd:$p" > "$D/base/$p"
done
probe='(require (quote [clojure.test :as t]) (quote bb-agent.surgical-io-test))
(binding [t/*report-counters* (ref t/*initial-report-counters*)]
  (t/test-vars [(resolve (quote bb-agent.surgical-io-test/edit-preview-validates-without-writing-or-verifying))])
  (System/exit (if (t/successful? @t/*report-counters*) 0 1)))'
bb -cp "$D/base/src:src:test" -e "$probe" # expected 1
bb -cp src:test -e "$probe" # expected 0
focused='(require (quote [clojure.test :as t]) (quote bb-agent.surgical-io-test) (quote bb-agent.knowledge-test) (quote bb-agent.v170-edit-noop-and-sse-cap-test))
(let [r (t/run-tests (quote bb-agent.surgical-io-test) (quote bb-agent.knowledge-test) (quote bb-agent.v170-edit-noop-and-sse-cap-test))]
  (System/exit (if (t/successful? r) 0 1)))'
bb -cp src:test:resources -e "$focused"
bb lint
```

The new dispatcher tests pass an explicit fixture outbox path and use a local approval stub; no external sends are needed.

### Runner repair receipt

The original candidate pulled `knowledge.clj` into the diff for a read-only guard helper. On the four candidate files the bare task exited 0, but the runner rejected two findings in that file (the existing long `-main` and file length; score 16). The repair leaves `knowledge.clj` byte-for-byte at `31245bd`. Preview uses the existing `knowledge/tier-of` classifier without calling the snapshotting guard; apply still uses the unchanged guard. The small preview adapter mirrors the guard's lexical home lookup, so a future change to that lookup should be checked against both paths.

- Persistent nREPL `(repair-probe)` replayed `old` → `new` via `handle-tool-request` before and after the repair, with a disposable home and outbox. In both runs, 1/1 protected-but-editable `brain/sample.txt` previews preserved the bytes and 1/1 applies wrote `new` with a snapshot; 2/2 requests (preview and apply) against the synthetic forbidden `brain/approval-baseline.edn` returned `:error` / `:forbidden` and left `old` unchanged. `edit-preview-and-apply-refuse-forbidden-target` ratchets the forbidden case in the registered surgical I/O suite alongside the original batch and snapshot tests. This is parity coverage, not another product outcome.
- The same original batch test still failed on the `31245bd` overlay (6/9 failures, exit 1: it wrote and verified instead of previewing) and passed on the repaired candidate (9/9, exit 0). Re-running `$focused` above: 70 tests, 462 assertions, zero failures/errors, exit 0; `bb lint` and `git diff --check 31245bd` exited 0.
- With the disposable environment above, `bb anti-slop $(git diff --name-only 31245bd -- src test)` on the repaired release scanned 3 files, score 0, zero findings, exit 0. To reproduce the original failure, extract the same three files plus `src/bb_agent/knowledge.clj` with `git show 549023a:<path>` into a disposable directory and pass those four copies to the same `bb anti-slop` task: 4 files, score 16, two findings, exit 0.
