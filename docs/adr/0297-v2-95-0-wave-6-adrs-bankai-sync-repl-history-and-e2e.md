# ADR 0297 — Wave 6: Backfilled ADRs, Beads-to-Bankai Sync, REPL History & Hybrid E2E Suite (`v2.95.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.95.0`

## Context

By `v2.94.0` the Babashka + Blood hybrid layer was wired into `discover_tools`, `bb blood:*`, and Telegram `/blood`, with `docs/BLOOD_HYBRID.md` shipped. Four follow-up gaps remained:

1. ADRs `0293`–`0296` were cited in `CHANGELOG.md` and `docs/BLOOD_HYBRID.md` without files on disk under `docs/adr/`.
2. Moving durable tasks from Beads to BloodBankai lacked a pure, idempotent migration seam.
3. `blood_repl.clj` had no durable command history or EDN session save/load.
4. Module-level tests existed across the hybrid layer, but no single live end-to-end suite exercised the full stack together.

## Decision

1. Backfill ADRs `0293`–`0296` under `docs/adr/` format-locked to `0290`, and update the `docs/BLOOD_HYBRID.md` appendix so it reflects the files on disk.
2. Add `src/bb_agent/blood_bankai_sync.clj` (`bead->bankai-spec`, `plan-sync`, `sync!`): pure Beads→BloodBankai mapping and idempotent deduplication on normalized title or `bead:<id>` label, without touching `.beads/tasks.edn` directly.
3. Add `src/bb_agent/blood_repl_history.clj` (`default-max-history` `200`, `push-history`, `load-history`, `append-history!`, `save-session!`, `load-session`): bounded de-duplicated line history and EDN session persistence via `bb-agent.atomic-io` (file lock + temp file + atomic rename) with forgiving reads on missing or corrupt UTF-8 files.
4. Add `test/bb_agent/blood_hybrid_e2e_test.clj`: live end-to-end suite exercising `tools`, `tool/blood`, `blood_schema`, `blood_codemode`, `blood_chat`, `blood_bankai`, `blood_verify`, `blood_repl`, `blood_doctor`, and `blood_bench`.
5. Ship via a 4-worker parallel `theseus v2.94.0` swarm with 100% disjoint file ownership and zero collisions.

## Verification

- `bb-agent.blood-bankai-sync-test` + `bb-agent.blood-repl-history-test` + `bb-agent.blood-hybrid-e2e-test` → `70` tests, `410` assertions, `0` failures, `0` errors.
- `bb certify` → run at release time for `v2.95.0`.
