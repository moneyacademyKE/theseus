# ADR 0311 — Live Session Forensic Fixes: Background-Job Progress Guard, Edit-Reset Shell-Batch Gate & Batch `edit_file` Path Inheritance (`v2.109.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

Forensic inspection of the most recent live Telegram production sessions (`telegram--1004253270604-topic-2109.edn`, `telegram-1608111860.edn`) surfaced three recurring runtime defect classes:

1. **Background-job statuses poisoned `progress_guard` (`telegram-1608111860.edn`):** `shell {:background true}` and `job_output` return `:status :running`, `:done`, or `:finished-no-exit-code`. Because `progress_guard/observe-round` mapped `(if (= :ok (:status r)) :ok :err)`, polling a background job 6× injected 6 synthetic `:err` entries into `recent-outcomes` and triggered false `:error-thrash` `:progress-halted` kills.
2. **`:shell-batch-gate` punished healthy `edit → verify` cycles (`topic-2109.edn`, 4 denials):** `tool_efficiency/single-shell-counts` never reset on successful file mutations (`edit_file`, `write_file`, `clj_edit`, `patch_file`), denying the 5th verification command in a long build turn.
3. **Batch `edit_file {:path ... :files [{:old_text ... :new_text ...}]}` dropped top-level `:path` (`topic-2109.edn`):** `edit-files-batch!` errored with `Batch edit failed on item #0: edit_file requires :path` instead of inheriting top-level `:path`/`:file`.

## Decision

1. In `progress_guard.clj`, ignore `:running` alongside `:denied`/`:loop-guard`, and classify only `(= :error (:status r))` as `:err` so `:ok`, `:done`, and `:finished-no-exit-code` never poison error ratios.
2. In `tool_efficiency.clj`, reset `single-shell-counts` on successful `edit_file`/`write_file`/`clj_edit`/`patch_file` calls while preserving the gate on unbatched recon shell loops.
3. In `tool/file_edit.clj`, inherit top-level `:path`/`:file` onto `:files` batch items that omit `:path`/`:file`.

## Verification

- `bb-agent.reliability-sla-test` + `bb-agent.tool-efficiency-test` + `bb-agent.file-edit-swarm-fixes-test` → `19` tests, `82` assertions, `0` failures, `0` errors.
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
