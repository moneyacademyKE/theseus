# ADR 0163 — Compare RSI failure signatures per tool call (v1.161.0)

**Decision:** Ship one substantial RSI feature: an exposure-aware failure-signature watch. The daily RSI report now identifies which measured signatures deserve investigation and gives both numerators and denominators, while `bb rsi evidence` exposes the full per-signature comparison. This materially improves the existing decision about where to investigate next; it is not a bundle of separate fixes.

| Evidence source | Capability checked | Design implication |
| --- | --- | --- |
| [OpenCrabs README](https://github.com/opencrabs/opencrabs/blob/main/README.md) | Self-improvement and persistent learning are part of the agent's workflow. | Keep feedback visible in the active improvement workflow instead of adding a separate dashboard. |
| [OpenCode contributing guide](https://github.com/anomalyco/opencode/blob/dev/CONTRIBUTING.md) | Explicit developer test commands and test guidance. | Ratchet the observed evidence failure with a deterministic test rather than treating an observed change as proof. |
| Theseus candidate | Matched windows, per-tool call exposure, complete receipt coverage, and a bounded daily watch. | Show sufficient context to prioritize follow-up without a causal claim. |

Web search returned HTTP 429 after its retry; the two public primary documents were read directly using bounded unauthenticated HTTPS requests. The host verified `main` at `3be67f13aa20fdd2990f601c306eca064064a72c` (ancestor of this checkout), with no occupied paths. Heal and doctor exited 0; runtime was healthy with empty outbox and pending-turn queues. The goal-health warning reproduced in a disposable fixture with 41 workspaces, 17 missing git metadata, 2 watcher-crash records, and 1 split halt; this established the warning shape, not the age or cause of live records. No live regression was confirmed and no live paths were accessed.

## Options and tradeoffs

Doing nothing costs no code but mistakes changes in traffic for changes in reliability. Comparing exact per-tool rates at the shared evidence seam reuses existing receipts and usage counters for both activation and daily reporting. Completeness gating still suppresses unsupported comparisons; an empty or sparse window is not proof that a signature was fixed. Small denominators and traffic-mix shifts can still produce noisy observations. The watch shows at most three new or worsening signatures, largest percentage-point delta first, with stable tie-breaking; counts give readers context to judge noise. No additional ledger scans, external calls, or dependencies; the added in-memory detail and ranking cost scale with measured distinct signatures. End-to-end latency was not benchmarked. Deliberately not built: significance thresholds, automated fixes, causal scoring, or changes to the receipt format or collection path.

## Release receipt

Persistent nREPL probe `(signature-probe)` populated synthetic usage and receipt logs in a disposable home, called `rsi evidence` through `cli/-main` and ran `rsi/cycle!` with proposals disabled. The matched windows ran from 2026-01-01 21:00 UTC to Jan 02 21:00, then through Jan 03 21:00. For three persistent signatures, the old raw-count direction was correct for **0/3**: shell 2/4 → 3/12 was marked worse, read_file 1/4 → 3/12 was marked worse, and edit_file 3/12 → 2/4 missed the regression. The candidate got **3/3** correct (lower, unchanged, higher). The daily report named **0/2 → 2/2** new or worsening measured signatures with both counts: edit_file 3/12 → 2/4 and repo_map 0/4 → 1/4 (both +25 pp). Search 1/4 → 0/4 with only 3 after receipts stayed unmeasured; write_file 1/4 → 0/4 with complete coverage stayed not seen after.

Regression test: `bb-agent.rsi-empirical-test/matched-signature-rates-use-own-tool-exposure-and-surface-a-watch`. To reproduce, use a fresh disposable directory `d` for `HOME`, `USERPROFILE`, and `THESEUS_HOME` on each run. For the isolated baseline only, extract `git show 8893a89:src/bb_agent/rsi_evidence.clj > "$d/rsi_evidence.clj"`, then run:

```sh
BASELINE_RSI="$d/rsi_evidence.clj" HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" bb -e '
(require (quote clojure.test) (quote bb-agent.rsi-empirical-test))
(load-file (System/getenv "BASELINE_RSI"))
(let [v (resolve (quote bb-agent.rsi-empirical-test/matched-signature-rates-use-own-tool-exposure-and-surface-a-watch))
      c (ref clojure.test/*initial-report-counters*)]
  (binding [clojure.test/*report-counters* c] (clojure.test/test-vars [v]))
  (System/exit (if (zero? (+ (:fail @c) (:error @c))) 0 1)))'
```

Baseline: exit 1, 5/10 assertions failed, 0 errors (wrong/missing rate classification and absent watch). The candidate ran the same fixture in the focused suites below: exit 0, 16 tests, 128 assertions, 0 failures or errors. The fixture has no outbound send path.

```sh
HOME="$d" USERPROFILE="$d" THESEUS_HOME="$d" bb -e '
(require (quote clojure.test) (quote bb-agent.rsi-empirical-test)
         (quote bb-agent.rsi-backlog-test) (quote bb-agent.rsi-backlog-2-test))
(let [r (apply clojure.test/run-tests
               (quote [bb-agent.rsi-empirical-test bb-agent.rsi-backlog-test bb-agent.rsi-backlog-2-test]))]
  (System/exit (if (clojure.test/successful? r) 0 1)))'
```
