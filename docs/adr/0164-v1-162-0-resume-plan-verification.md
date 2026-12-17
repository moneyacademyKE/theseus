# ADR 0164 — Resume Plan Engine verification without redoing completed steps (v1.162.0)

**Status:** Implemented and focused-verified; full release checks run by the release runner. **Pillar:** Agent Effectiveness.

## Context and alternatives

When the last step completes or is skipped and the required whole-plan check fails, Plan Engine saves the terminal steps but leaves the plan active. Previously the Telegram card inferred archive from step counts, resume discovery ignored the plan, and the turn completion gate saw no unfinished steps. The saved check had no direct retry action. An agent could report success or re-mark a step just to rerun verification, potentially overwriting its witness.

| Approach | Checked behavior | Implication |
|---|---|---|
| [OpenCrabs README, Plan Mode](https://github.com/opencrabs/opencrabs/blob/main/README.md#plan-mode-design-approve-execute) | Separates a design/approval track from execution with a checklist; the README also documents session resume. | Separate execution state from design and use the existing resume path. |
| [OpenCode README](https://github.com/anomalyco/opencode/blob/dev/README.md#agents) | Offers read-only `plan` and full-access `build` agents. | Role separation is useful for planning, but is not a substitute for a visible verification state in this execution workflow. |
| Keep existing behavior | No implementation cost. | Repairing a failed check requires knowledge of a workaround and can erase step evidence. |
| Theseus: derive pending verification and retry it directly | Preserve completed/skipped records; reuse the saved check, resume limit, event and archive paths. | Small code change with a complete recovery workflow, including plans saved before the update. |

Search returned HTTP 429 after its retry. Bounded unauthenticated reads of both linked projects' raw READMEs supplied the comparison; this is not a claim about undocumented peer behavior.

## Decision and tradeoffs

This is one substantial capability: make a plan recoverable from a failed final check across the active tool, turn completion guard, and resume discovery, without redoing work or changing its evidence. Derive the state only for an active plan with terminal steps and a stored whole-plan check. Offer `plan {action: "verify_all"}` to rerun the existing check in the configured workspace. Reject it for unfinished or archived plans. Only a successful check archives the plan. An attempted retry preserves step notes, reasons and timestamps regardless of the result.

This adds a small state check; it does not run a subprocess on render or on discovery. A recovery adds the latency of the explicitly requested check and may add a provider round for the existing bounded completion nudge. A status-only request with a pending check may also get that nudge; the existing completion-gate setting and resume limits still apply. No new permission, dependency, durable file format, automatic retry loop, approval model, or retired route is added.

Host evidence: heal and doctor exited 0, runtime health was OK with zero queued/dead outbox items and pending turns. Doctor warned about 41 goal workspaces (17 missing Git, two watcher crashes, one split halt). A single disposable workspace with no Git, a synthetic watcher error and a halt bundle reproduced `missing-git=1, watcher-crashes=1, split-halt=1` via `format-health` / `audit-goals`; it did not establish a live regression. No live workspace or log was inspected; no override.

## Evidence

Persistent `repl_eval`, before editing and after reloading: initialize `Build` and `Review` with `:verify_all_cmd "test -f marker"`, complete step 1 with a witness, skip step 2 with a reason, then create `marker` and call `verify_all`. Use a disposable workspace as `cfg/home` and `:cwd` with an explicit temporary `:outbox-root`. In one scenario per revision, the final check initially exited 1 on both. False archive claims went from 1/1 to 0/1; resume discovery went from 0/1 to 1/1; after repair, explicit retries archiving the plan went from 0/1 (unsupported) to 1/1 (exit 0, unchanged step records). With a fake provider, premature `Done.` previously finalized after one request; the candidate sent a nudge on request two, ran the retry and returned a final on request three, with one archive instead of zero (one scripted turn per revision).

Regression ratchet: `failed-final-check-is-resumable-and-retry-preserves-step-evidence` and `turn-nudges-verification-instead-of-accepting-premature-final` in registered `bb-agent.plan-engine-v2-test`. For absence, under disposable `HOME`, `USERPROFILE`, `THESEUS_HOME` and `TMPDIR`, export `git show HEAD:src/bb_agent/$f.clj` for `f` in `plan core tools` to that directory. Use `bb -cp src:test -e` to require the test namespace, `load-file` the exported files in order `plan`, `tools`, `core`, then invoke `clojure.test/test-vars` with those two vars and exit 1 on failed assertions. Checkout baseline `aab11704` returned exit 1 on the two regression tests, with assertion failures and zero errors (false archive, no resume/retry, no corrective turn). On the candidate, use `bb -cp src:test -e` to require and `clojure.test/run-tests` on `bb-agent.plan-engine-v2-test`, `bb-agent.plan-goal-parity-test`, and `bb-agent.plan-and-subagent-test`: exit 0 across all three focused suites, with no failures or errors.

Bare `bb anti-slop` found 204 findings on the exact base and 205 on the original candidate (exit 1 on both). The repair factors pure plan projections into `plan-progress`, which is itself covered by certification, and reuses the existing turn gate rather than editing legacy `core.clj`. Telegram's next-action button now prefers the pending check to unrelated work. `telegram-next-action-prefers-plan-verification-to-other-work` failed three assertions on the base without errors. The repaired candidate passed all three focused suites (12 tests, 94 assertions), and `bb anti-slop` on all six changed source/test files passed with zero findings. The runner enforces this changed-file gate and all other release gates independently.
