# ADR 0306 — Wave 14: Strangler Hybrid Kernel #2 `blood-brain-search`, `blood_session_scan` Live Wiring, `bb heal` Ephemeral Pruning & Roster (`v2.104.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.104.0`

## Context

`~/Theseus/brain` had grown to `22 MB` (`307` markdown files), making full-text ranked search an ideal **Option 2 (Strangler Hybrid) Kernel #2** in native Blood `v0.0.23`. Simultaneously, three Wave 13 components needed final live wiring: `blood_session_scan` into `tools/definitions` + `tool/handlers`, `prune-stale-ephemeral-sessions!` into `bb heal` (`self_heal.clj`), and the 4 Wave 13 unit suites into `unit_runner.clj`.

## Decision

1. **Native Blood `blood-brain-search` kernel (`/Users/moe/blood-brain-search` → `/Users/moe/.local/bin/blood-brain-search`, `295 KB` `arm64`):** Zero-GC recursive markdown walker with TF saturation, path-match boost, multi-term bonus, best-line snippet extraction, and JSON/human output (`blood test 2/2`, `blood check`, `blood lint 0 findings`). Wired into Theseus via `src/bb_agent/blood_brain_search.clj` (graceful pure-Babashka fallback with identical top-hit & score parity), `test/bb_agent/blood_brain_search_test.clj`, and `bb blood:brain <query>` in `bb.edn`.
2. **Live `blood_session_scan` tool wiring (`src/bb_agent/tools.clj`, `src/bb_agent/tool.clj`, `test/bb_agent/blood_scan_tool_wiring_test.clj`):** Wired `session-scan-definition` and `session-scan-handlers` into `tools/definitions`, `tools/optional-tools`, and `tool/handlers` so `discover_tools` and `tool/handle-tool-request` can discover and run `blood_session_scan` live.
3. **`bb heal` ephemeral session pruning (`src/bb_agent/self_heal.clj`, `test/bb_agent/self_heal_ephemeral_test.clj`):** Wired `state-hygiene/prune-stale-ephemeral-sessions!` through `self_heal`'s pure `:fs/delete` directive executor (dry-run reports `:stale-ephemeral-sessions`, `--apply` prunes and counts observed deletions).
4. **Test roster (`test/bb_agent/unit_runner.clj`):** Registered all 4 Wave 13 unit suites (`bb test-roster`: `346` named / `346` required, `0` ghosts, `0` unparsed).
5. **Docs (`docs/BLOOD_HYBRID.md`):** Updated through `v2.103.0` / ADR `0305` (new §13, verified against live source).

## Verification

- **Live benchmark on `22 MB` (`/Users/moe/Theseus/brain`, `307` files):** `blood-brain-search` ran full TF + path boost + snippet extraction + sort in **`66.47 ms`** (`2.00×` faster than Babashka doing bare `str/includes?`).
- `bb lint` on all 8 modified/new Wave 14 Clojure files → `errors: 0, warnings: 0`, exit `0`.
- All 6 Wave 14 + E2E suites → `48` tests, `354` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.104.0`.
