# ADR 0239 — Inspect live Clojure specs from the RDD REPL (v2.38.0)

## Decision

Add `kind=spec` to `repl_eval`'s `inspect` action. A developer can check the spec **actually registered in the current session** without writing and interpreting a custom evaluation. This is one substantial RDD capability: it connects the tool schema, the live session and a structured result, not a change to how the REPL displays text.

Dispatch to `bb-agent.repl-retest/inspect-spec!` beside the other specialized inspectors. Validate the two segments, construct a keyword as data, then query `clojure.spec.alpha/get-spec` and `describe` in the caller's session. Do not load the target namespace. An absent spec is a successful lookup with `:spec/registered? false`; an invalid request, a failed evaluation or an inconsistent reply is an error, not evidence of absence. Leave the shared inspector and its `sample` and `find-doc` contracts intact.

## Feature comparison and external context

| Option/system | Capability in this comparison | Benefits | Trade-offs |
|---|---|---|---|
| Theseus candidate (chosen) | Inspect one live Clojure spec in the active nREPL and distinguish registered from absent | Uses the existing RDD action/session and returns the runtime description | Clojure-specific; no catalog scan or conformance run |
| OpenCrabs | Public primary README describes its agent/runtime workflow; no claim of Clojure `spec` introspection | Useful comparable agent-harness context | Different product/runtime; not a like-for-like spec API |
| OpenCode | Public primary README describes coding-agent workflows; no claim of Clojure `spec` introspection | Useful peer workflow context | Does not establish a comparable live Clojure REPL capability |
| Do nothing | Keep existing inspector kinds only | Zero implementation and latency cost | Leaves this live spec-inspection request unsupported |
| Enumerate all specs | Search/report an entire session registry | Broader discovery | Unbounded/noisy output and unnecessary latency/exposure for the one-key workflow |

Primary docs fetched in bounded unauthenticated reads: [OpenCrabs README](https://raw.githubusercontent.com/opencrabs/opencrabs/main/README.md) and [OpenCode README](https://raw.githubusercontent.com/anomalyco/opencode/dev/README.md). Web search returned HTTP 429 after its retry. The README comparison is contextual, not evidence that either peer implements a matching endpoint.

## Benefits, costs and risk

Doing nothing costs no code but requires callers to assemble their own lookup and distinguish missing keys from session failures. A single lookup avoids enumerating the registry. It still costs a session round trip, and complex descriptions can be large. No latency improvement was measured. Results describe this session only: an unloaded namespace may register the same key later. We deliberately omit discovery, arbitrary forms, conformance checks and a second registry or cache.

## Empirical receipt

The original worker's pre-edit transcript was unavailable. Before promoting the repair, we replayed the **public** action in a persistent REPL on an isolated `git archive 319529df` and repeated it on the candidate. Set `THESEUS_HOME`, `HOME` and `USERPROFILE` to a fresh temporary directory and `THESEUS_TEST_OUTBOX_ROOT` to its `outbox` subdirectory. In a fresh `bb` REPL in the disposable workspace evaluate:

```clojure
(require '[bb-agent.repl :as repl] '[bb-agent.repl-session :as rs])
(let [cwd (System/getProperty "user.dir")
      run #(repl/run-repl-tool! (assoc % :cwd cwd :session/id "spec-lookup"))]
  (try
    (run {:action "eval" :code "(require '[clojure.spec.alpha :as s]) (s/def :theseus-rdd-regression/id pos-int?) :defined"})
    (mapv #(select-keys (run {:action "inspect" :kind "spec" :target %}) [:status :value])
          [":theseus-rdd-regression/id" "theseus-rdd-regression/id" ":theseus-rdd-regression/absent"])
    (finally (rs/stop-server! cwd))))
```

Registration returned `:defined` on both trees. The base rejected all three requests as invalid (0/3 correct). The candidate returned `:ok` with `:spec/value pos-int?` for both spellings and `:spec/registered? false` for the missing key (3/3 correct). The regression tests in `bb-agent.rdd-journal-test` are `inspect-spec-resolves-qualified-keyword-and-symbol-targets`, `inspect-spec-rejects-malformed-targets-before-evaluation` and `inspect-spec-distinguishes-bad-replies-from-an-absent-spec`.

Run in separate disposable homes as above:

```sh
bb -e '(require (quote [clojure.test :as t]) (quote bb-agent.rdd-journal-test) (quote bb-agent.v1118-rdd-introspection-reload-test)) (let [r (t/run-tests (quote bb-agent.rdd-journal-test) (quote bb-agent.v1118-rdd-introspection-reload-test))] (System/exit (if (zero? (+ (:fail r) (:error r))) 0 1)))'
bb lint
bb anti-slop src/bb_agent/repl.clj src/bb_agent/repl_retest.clj src/bb_agent/tools.clj test/bb_agent/rdd_journal_test.clj
```

For the negative control, load the candidate's `test/bb_agent/rdd_journal_test.clj` with `load-file` instead of requiring the held draft's version of that suite. The same two suites with these checks exposed 20 failures and 2 errors on the held draft. The candidate passed all 12 tests / 118 assertions (exit 0). `bb lint` reported 0 errors and 0 warnings; the changed-file audit found 0 issues in 4 files (both exit 0).

## Recommendation

Keep the specialized lookup. Leave version stamping, independent release checks, publication and service verification to the runner.
