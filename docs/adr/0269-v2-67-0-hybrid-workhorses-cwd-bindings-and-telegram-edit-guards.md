# ADR 0269: Hybrid Direct-Workhorse Mode, Pre-Bound `cwd`/`repo` in `run_workflow`, & Telegram Edit No-Op Guards (`v2.67.0`)

- **Date:** 2026-12-26
- **Status:** Accepted & Verified (`v2.67.0`)

## Context

Empirical comparison of Turn 91 (`40` `run_workflow` calls, `12.2 min`) against direct parallel tool calling showed pure `:tools/mode :codemode` handicapped everyday edits/reads:
1. Simple `sed`/`grep`/`read`/`edit` calls were wrapped in Clojure strings inside JSON, causing a 10–15% delimiter/JSON failure rate and 1-command-per-round boilerplate.
2. Scripts re-declared `(def repo "/Users/moe/theseus/theseus")` on 9 of the first 12 calls.
3. Setting `:tools/mode :hybrid` would have been silently promoted back to `:codemode` on Round 3 because `core.clj`'s `promote-hybrid?` did not restrict auto-promotion to `:classic`.
4. Pre-restart logs also surfaced a benign Telegram `400 message is not modified` throwing `[turn-error]` on a non-flow edit and one `Bad Request: message text is empty` on a Flow Card upsert.

## Decision

1. **Upgrade `:tools/mode :hybrid` (`tools.clj`, `core.clj`, `config.edn`):** Expand `core-hybrid-tools` to the 8 direct workhorses (`read_file`, `write_file`, `edit_file`, `clj_edit`, `search`, `shell`, `plan`, `run_workflow`), restrict auto-promotion in `core.clj` to `:classic` only so explicit `:hybrid` stays `:hybrid`, and switch live `config.edn` to `:tools/mode :hybrid`.
2. **Pre-bind `cwd` & `repo` in `run_workflow` (`workflow.clj`, `workflow_helpers.clj`):** Expose `cwd` and `repo` directly in the SCI sandbox.
3. **Telegram Edit Guards (`telegram_delivery.clj`, `telegram_flow.clj`):** Treat `400 message is not modified` as `{:ok true :not-modified? true}` inside `edit-message-text!` globally, and skip blank HTML in `telegram_flow/do-upsert!`.

## Consequences

- Theseus fires parallel direct reads/edits/searches/shell calls with zero escaping tax while keeping `run_workflow` + all 36 `t/*` tools for true batch/CodeGraph fan-outs (~82% smaller than `:classic`).
- Zero duplicate-edit turn crashes or empty-message Flow Card rejections.
