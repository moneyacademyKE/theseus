# ADR 0302 — Session-Log Forensic Fix Swarm: 5 Runtime Defect Classes Closed (`v2.100.0`)

- **Date:** 2026-12-28
- **Status:** Accepted
- **Version:** `v2.100.0`

## Context

A Babashka forensic scan of `655` live tool calls across `default.edn` (`54` turns, `1.78 MB`) and `19` swarm session logs surfaced five crisp, recurring runtime defect classes:

1. `ClassCastException` (`PersistentArrayMap cannot be cast to CharSequence`) inside `shell` when a non-string arg slipped into `:cmd` / `:commands` / `:cwd`.
2. Misclassified `:failure/kind` in `tool_hints.clj`: `old_text not found` snippets containing the word `timeout` classified as `:timeout`, and syntax-guard `"Refused: invalid Clojure syntax..."` messages classified as `:permission-denied`.
3. Polluted Crystallizer recovery hints in `crystallizer.clj`: cross-project absolute paths (`/Users/moe/Projects/infered-local/...`, `/Users/moe/bloodbankai/...`) and generic/empty no-op hints (`shell:`, `edit_file`, `read_file`).
4. `telegram_send_file` advertised and called `7` times in headless CLI sessions with no `:telegram/chat-id`.
5. Silent denials (`:denial/source nil`, missing `:error/message`) after session slimming/compaction in `session.clj`.

## Decision

Closed all five defect classes in one 5-worker parallel **`theseus v2.99.0`** swarm with 100% disjoint file ownership:

1. **`src/bb_agent/tool/process.clj` + `test/bb_agent/shell_cce_guard_test.clj`:** Guarded all 9 string seams (`:cmd`, `:commands`, `:commands[i]` before spawning, `:cwd`, args map, `run-verify-cmd!`, `browser_cli`, `document_read`, `git_*`) with structured `common/error-result` naming the invalid type (`11` tests / `95` assertions).
2. **`src/bb_agent/tool_hints.clj` + `test/bb_agent/tool_hints_classify_test.clj`:** Ignored embedded `"Closest match near line ..."` snippets before matching, prioritized `:not-found` over `:timeout` for `old_text not found`, and excluded syntax/edit validation refusals from `:permission-denied`.
3. **`src/bb_agent/crystallizer.clj` + `test/bb_agent/crystallizer_hygiene_test.clj`:** Added `out-of-scope-paths` / `out-of-scope-hint?` (segment-boundary workspace check) and `generic-hint?` at both `record-recovery!` and `lookup-hint` (`7` new tests / `55` assertions; `11`/`102` with `v1199-sensor-crystallizer-test`).
4. **`src/bb_agent/tools.clj` + `test/bb_agent/tools_cli_channel_gate_test.clj`:** Omitted `telegram_send_file` from `active-definitions` when `:telegram/chat-id` is absent/nil, preserving it whenever a chat binding exists (`e2e.tool-advertisement-test` green).
5. **`src/bb_agent/session.clj` + `test/bb_agent/session_denial_preserve_test.clj`:** Preserved `:denial/source` and bounded `:error/message` across hot slimming and compaction on `:denied` and `:error` tool results (`session-test` green).

## Verification

- `bb lint` across all 10 modified/new files → `errors: 0, warnings: 0`, exit `0`.
- All 5 new suites + `v1199-sensor-crystallizer-test` + `e2e.tool-advertisement-test` + `session-test` → `59` tests, `399` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.100.0`.
