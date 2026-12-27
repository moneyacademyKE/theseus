# ADR 0303 — Strangler Hybrid Kernel `blood-session-scan`, CLI Thread Isolation (`--new` / `THESEUS_CLI_ISOLATE`), & Roster Closure (`v2.101.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.101.0`

## Context

Following the `v2.99.0` Hybrid vs. Blood-Only Gap Analysis and `v2.100.0` 5-bug forensic fix swarm, three high-leverage items remained:

1. Scanning `56+ MB` (`348` files, `34,854` tool results) of Theseus session logs in Babashka SCI incurs interpreter/GC overhead — an ideal **Option 2 (Strangler Hybrid)** target for a native Blood `v0.0.23` kernel.
2. Parallel headless `theseus "<prompt>"` workers without `--thread` piled into `default.edn` (`1.78 MB`, `54` turns).
3. The 5 new `v2.100.0` Fix Swarm test suites were not yet registered in `test/bb_agent/unit_runner.clj`.

## Decision

1. **Native Blood `blood-session-scan` kernel (`/Users/moe/blood-session-scan` → `/Users/moe/.local/bin/blood-session-scan`, `263 KB` `arm64`):** Single-pass zero-GC scanner counting turns, halted turns, `progress_halted`, tool results, errors, denials, `ClassCastException`, `old_text not found`, `Refused: invalid`, and Telegram no-chat-binding failures (`blood test 3/3`, `blood check`, `blood lint 0 findings`). Wired into Theseus via `src/bb_agent/blood_session_scan.clj` (graceful pure-Babashka fallback with identical marker counts), `test/bb_agent/blood_session_scan_test.clj`, and `bb blood:scan` in `bb.edn`.
2. **CLI thread isolation (`src/bb_agent/cli_agent.clj`, `test/bb_agent/cli_agent_isolate_test.clj`):** Added `--new` / `--ephemeral` flags and `THESEUS_CLI_ISOLATE=1` env var generating unique `cli-ephemeral-<12-hex>` session IDs (stripped hyphens from UUID prefix), while keeping explicit `--thread`/`--session` and bare `theseus PROMPT` 100% backwards-compatible.
3. **Test roster (`test/bb_agent/unit_runner.clj`):** Registered all 5 `v2.100.0` Fix Swarm suites (`bb test-roster`: `334` named / `334` required, `0` ghosts, `0` unparsed).

## Verification

- **Live benchmark on `56.46 MB` (`348` files, `34,854` tool results):** `blood-session-scan` scanned all 10 markers in **`137.49 ms`** (`2.03×` faster than pure Babashka scanning just 1 marker).
- `bb lint` on all modified/new Clojure files → `errors: 0, warnings: 0`, exit `0`.
- `bb-agent.blood-session-scan-test` → `4` tests, `23` assertions, `0` failures, `0` errors (native and fallback counts identical).
- `bb-agent.cli-agent-isolate-test` + `e2e.cli-agent-test` → `29` tests, `163` assertions, `0` failures, `0` errors.
- Direct run of 5 newly rostered `v2.100.0` suites → `46` tests, `313` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.101.0`.
