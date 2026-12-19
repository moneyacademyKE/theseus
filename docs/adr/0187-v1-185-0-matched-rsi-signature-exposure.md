# ADR 0187 — Compare matched RSI signature exposure (v1.185.0)

## Decision

Extend `bb rsi evidence ACTIVATION --days N --signature KEY` with per-day matched exposure and an equal-day rate delta. This is one substantial RSI capability: a release reviewer can now audit whether an exact failure signature moved consistently across comparable days and see which days supplied no evidence, without reconstructing denominators or doing statistics from a full fleet dump. Existing directional counts remain; the added fields do not change any promotion decision.

| System | Evidence and tradeoff |
| --- | --- |
| [OpenCrabs decision-cache design](https://github.com/opencrabs/opencrabs/blob/fcc8322c60bc94a83f90e0f350cbabda21e00ca7/src/docs/reference/DECISIONS.md) | Shadow mode keeps asking the model while recording what the cache would have done. It preserves a comparison before promotion, but addresses cache decisions rather than observational tool error rates. |
| [Promptfoo](https://github.com/promptfoo/promptfoo/blob/c31dbb1234b99f200db072172df069830c303b6d/README.md) | Side-by-side evaluations and regression checks compare variants on explicit inputs. That gives stronger case control but does not directly answer whether an exact signature fell in observed tool traffic. |
| Theseus | Audit reconciled, activation-relative pairs from existing owned ledgers. Keep pending and unmatched pairs visible; don't infer causation or automate rollout. |

Doing nothing has no implementation cost but leaves the reviewer to join the full report and compute comparisons manually. Pooling the calls is simpler but can reverse the direction when traffic shifts. Equal-day weighting keeps the same day mix before and after, at the cost of giving sparse paired days the same voice as busy ones; the raw call counts remain visible. Only single-owner signatures with positive reconciled exposure on both sides contribute. A missing receipt is not a success. Coverage reconciliation is observational, not proof that the inputs or environment were identical; small samples can still mislead. No confidence score, adoption threshold, automatic promotion, new storage or dependencies. Extra work is in-memory receipt ownership collection and a bounded pass over the requested days, with no extra ledger reads or network calls. Wall-clock latency was not benchmarked.

## Host triage

The host reported healthy runtime (v1.180.0), zero pending/dead outbox or turns, heal exit 0 and doctor exit 0. Doctor warned of 41 goal workspaces (17 missing Git, two watcher crashes, one split halt). The owned `goal-health-graveyard-audit-and-doctor-test` reproduced the audit warning behavior (1 test / 7 assertions, exit 0); the actual workspace counts and watcher history were not independently verified. No confirmed live regression justified overriding RSI.

## Release receipt

Persistent nREPL called `bb-agent.cli/-main` with `rsi evidence 2026-01-04T12:00:00Z --days 4 --signature shell:fixture`, fixing the clock at `2026-01-07T12:00:00Z` and writing the six synthetic daily samples from `focused-signature-compares-matched-exposure`. Baseline focus had no matched summary or matched-day rows; candidate exposed 4/4 pair statuses (2 matched, 1 missing a success receipt, 1 pending). On the matched days, 2/2 → 7/8 and 2/8 → 0/2 both fell, yielding −18.75 percentage points on the equal-day mean, although pooling misleadingly goes 4/10 → 7/10. The short report returns sufficient evidence without the fleet report.

Regression ratchet: `bb-agent.rsi-empirical-test/focused-signature-compares-matched-exposure` failed both value assertions on the isolated HEAD source overlay (exit 1, zero errors) and passed both assertions on the candidate (exit 0). Focused RSI suite, standalone `bb-agent.chaos-certification-test` (3 tests, 13 assertions), and `bb lint` exited 0. Reproduction (from the supplied checkout; the fixtures use their own test home, and this path makes no sends or outbox writes):

```sh
d=$(mktemp -d "$PWD/.rsi-test.XXXXXX")
trap 'rm -rf "$d"' EXIT
mkdir "$d/home"
export HOME="$d/home" USERPROFILE="$d/home" THESEUS_HOME="$d/home" TMPDIR="$d/home"
for f in rsi rsi_evidence; do git show HEAD:src/bb_agent/$f.clj > "$d/$f.clj"; done
for mode in baseline candidate; do
  bb -e '(when (= "baseline" (second *command-line-args*))
           (doseq [f ["rsi_evidence" "rsi"]]
             (load-file (str (first *command-line-args*) "/" f ".clj"))))
         (require (quote [clojure.test :as t]) (quote bb-agent.rsi-empirical-test))
         (binding [t/*report-counters* (ref t/*initial-report-counters*)]
           (t/test-vars [(var bb-agent.rsi-empirical-test/focused-signature-compares-matched-exposure)])
           (let [r @t/*report-counters*]
             (System/exit (if (t/successful? r) 0 1))))' "$d" "$mode"
  echo "$mode exit=$?"
done
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.rsi-empirical-test))
       (System/exit (if (t/successful? (t/run-tests (quote bb-agent.rsi-empirical-test))) 0 1))'
bb lint
```

### Combined-suite follow-up

The prior handoff reported a nonzero combined run. That result did not reproduce in fresh disposable homes: the source baseline (HEAD copies of `rsi` and `rsi_evidence`, excluding only the new test) passed 15 tests / 126 assertions; the candidate, including the new test, passed 16 tests / 128 assertions. A second candidate run in another fresh home also passed all 128 assertions (exit 0). All three runs reported zero failures and errors. The earlier nonzero result remains unexplained; the reruns do not establish its cause.

To reproduce the combined comparison, reuse the source copies above and give each mode a fresh home and temp directory:

```sh
for mode in baseline candidate; do
  mkdir -p "$d/combined-$mode/home" "$d/combined-$mode/tmp"
  (
    export HOME="$d/combined-$mode/home" USERPROFILE="$d/combined-$mode/home"
    export THESEUS_HOME="$HOME" TMPDIR="$d/combined-$mode/tmp"
    bb -e '(require (quote [clojure.test :as t])
                    (quote bb-agent.rsi-empirical-test)
                    (quote bb-agent.chaos-certification-test))
           (let [[root mode] *command-line-args*]
             (when (= mode "baseline")
               (doseq [f ["rsi_evidence" "rsi"]]
                 (load-file (str root "/" f ".clj")))
               (ns-unmap (quote bb-agent.rsi-empirical-test)
                         (quote focused-signature-compares-matched-exposure)))
             (System/exit
              (if (t/successful? (t/run-tests (quote bb-agent.rsi-empirical-test)
                                             (quote bb-agent.chaos-certification-test))) 0 1)))' "$d" "$mode"
  )
  echo "$mode combined exit=$?"
done
```
