# ADR 0305 — Wave 13: Test-Tree `:repl-gate` Exemption, Ephemeral Session Pruner, `blood_session_scan` Tool & CLI Flags (`v2.103.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.103.0`

## Context

Wave 12's `cli-ephemeral-*.edn` log audit showed all five `v2.100.0` defect classes held at zero, while surfacing one remaining friction pattern: `:repl-gate` blocked edits to `test/**/*.clj` (including brand-new test files and `unit_runner.clj`), burning a round-trip per worker. Meanwhile, `--new` ephemeral sessions needed a TTL pruner in `state_hygiene.clj`, `bb blood:doctor`/`blood:bench` needed `--include-scan`/`--baseline` flags, `blood_session_scan` needed a structured tool schema & handler, and the 4 Wave 12 suites needed roster registration.

## Decision

Built via a 6-worker max-parallel **`theseus v2.102.0 --new`** swarm (100% disjoint file ownership, all 6 lanes landed cleanly):

1. **Test-tree `:repl-gate` exemption (`src/bb_agent/repl.clj`, `test/bb_agent/repl_gate_test_exempt_test.clj`):** Exempted `(^|/)test/.*\.(clj|cljc|cljs|bb)$` from `:repl-gate` while keeping production `src/**/*.clj` and lookalike paths (`contest/`, `latest/`) strictly gated (`15` tests / `151` assertions with `repl-test`).
2. **Ephemeral session pruner (`src/bb_agent/state_hygiene.clj`, `test/bb_agent/state_hygiene_ephemeral_test.clj`):** Added `prune-stale-ephemeral-sessions!` (`default-stale-ephemeral-ttl-ms` 7 days, strict `^cli-ephemeral-.+\.edn$` gate, symlink/regular-file/age-boundary guards, `fs/delete`, dry-run support) — `default.edn` and `cli-thread-*.edn` are untouchable by construction (`26` tests / `112` assertions with `state-hygiene-lock-test`).
3. **CLI flags (`bb.edn`, `test/bb_agent/blood_scan_flags_test.clj`):** Added `--include-scan` and `--baseline` to `bb blood:doctor`, and `--include-scan` to `bb blood:bench`, keeping bare invocations 100% backwards-compatible (`6` tests / `17` assertions).
4. **`blood_session_scan` tool schema & handler (`src/bb_agent/tool/blood_schema.clj`, `src/bb_agent/tool/blood.clj`, `test/bb_agent/tool_blood_scan_test.clj`):** Added `session-scan-definition` and `run-blood-session-scan-tool` / `session-scan-handlers` with string-boolean `flag-on?` safety and graceful `:binary-missing` (`35` tests / `480` assertions across all 3 tool-blood suites).
5. **Test roster (`test/bb_agent/unit_runner.clj`):** Registered all 4 Wave 12 unit suites (`bb test-roster`: `342` named / `342` required, `0` ghosts, `0` unparsed).
6. **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.102.0` / ADR `0304` (`+112/-15` lines).

## Verification

- `bb lint` on all 9 modified/new Wave 13 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- All 9 Wave 13 + E2E suites → `99` tests, `998` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.103.0`.
