# ADR 0205 — v2.4.0: Zero-Arg `repl_eval` `action: "retest"` (Live RDD Red-to-Green Fast Loop)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + `neorepl` (`,retest`) / `ClojureMCP` (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`bb-agent.repl` + `bb-agent.repl-ops` already persist complete, workspace/session-scoped test run metadata (`:test/rerun`, `:test/failing-vars`, `:test/selection`, `:test/run-id`) into `state/repl-journal.edn`. However, re-running failing tests after an edit still required either:
1. Manually copying failing var names into a new `repl_eval {:action "test" :vars [...]}` call, or
2. Running a 2-step `history` → `test :run-id` sequence.

In `neorepl`, `,retest` collapses that entire post-edit verification loop into a single zero-argument command that reloads edited namespaces and re-runs only the failing vars (or the previous selection when green).

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs (shell `bb test`) | `neorepl` / CIDER `,retest` | Theseus `v2.3.0` (`repl_eval`) | Theseus `v2.4.0` (`repl_retest.clj` + `repl_eval`) |
|---|---|---|---|---|
| **Post-edit failure re-run** | Re-runs whole test file/suite in cold subprocess (~1–4s) | 1-command `,retest` in live REPL | Manual `:vars` copy or 2-step `history` + `:run-id` | 1 zero-arg call: `repl_eval {:action "retest"}` (~10–40 ms in live nREPL) |
| **Failing-vars narrowing** | Manual CLI filter | Yes | Computed (`:test/rerun`) but manual to invoke | Automatic (`:retest/mode :failing-vars`); `:all? true` or green fallback uses `:last-selection` |
| **Source + test reload** | Cold JVM/bb startup | Live reload | `:reload? true` default | Reloads matching source + test ns by default (overridable via `:reload? false`) |
| **Before/after diffing** | None | Manual | `compare-tests` via `:run-id` | Records `:test/run-id` + `:retest/from-run-id` so `compare-tests` works directly |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Dedicated `repl_retest.clj` (`resolve-retest-target` + `retest!`)** | 1 | 5 | Pure target resolution decoupled from nREPL I/O; keeps `repl.clj` and `repl_ops.clj` under 500 LOC; zero new state files | Requires at least one prior `action="test"` in the workspace/session; returns a clear error otherwise |
| **Auto-narrow to `:test/rerun` unless `:all? true`** | 1 | 5 | Cuts post-edit verification to only broken vars in milliseconds while preserving `:all? true` to confirm full-selection green | When last run had 0 failures, automatically falls back to `:last-selection` so retest is always useful |

## 4. False-Positive & Latency Risk Check

- **Scope isolation:** Uses the exact same `{:cwd (canon-dir cwd) :session/id sid}` journal scope as `test` and `compare-tests` — never leaks test selections across sessions or workspaces.
- **Latency:** Reads only the last scoped entry from `repl-journal.edn` (`<1 ms`) and executes targeted `test-vars` in the existing warm nREPL session (`~10–40 ms` vs `~1,500–3,500 ms` cold `bb test`).

## 5. Recommendation

Add `src/bb_agent/repl_retest.clj`, wire `action: "retest"` into `repl/run-repl-tool!` and `tools.clj`, add unit tests in `test/bb_agent/repl_retest_test.clj` (registered in `bb.edn`), and add chaos probe `:repl-retest-narrows-to-failing-vars-and-recovers-to-green` (`239/239`).
