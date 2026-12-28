# ADR 0320 — Zero Open Beads (`bd-b25b`), 9-Kernel Parity, Tier-1 LLM Tools & Roster Closure (`v2.118.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.118.0`)
- **Context:** Following the `v2.117.0` empirical gap analysis, five concrete gaps remained: (1) P1 `bd-b25b` TikTok channel silent delivery loss; (2) invisible `:queued`/`:sending`/`:unconfirmed` social-video backlog in `bb doctor`; (3) 4 new Blood kernels missing from `blood_doctor`, `blood_bench`, `blood_health_watch`, and Telegram `/blood`; (4) 4 new Blood kernels not yet exposed as direct LLM tools; and (5) 2 `RUN-BUT-NOT-REQUIRED` suites in `unit_runner.clj` plus 2 stale `:in-progress` beads (`bd-363e`, `bd-40e6`).

## Decision

Close all five gaps in one verified release (`v2.118.0`):

1. **`bd-b25b` TikTok Delivery Class-of-Defect (`modules/social-video/`):**
   - Added pure claim-phase state machine (`social_video_claim.clj`: `:downloading` → `:uploading` → `:sent`/`:failed`/`:unconfirmed`).
   - Abandoned pre-upload claims are retried; abandoned post-upload and absent-phase legacy `:sending` claims expire to `:unconfirmed` without replay.
   - `tiktok_watch.clj` merges only terminal outcomes into `creator-seen.edn`, isolates per-candidate failures, caps deliveries per tick (`3`), and clamps per-video download budget inside the `300,000 ms` slot.
2. **Doctor Social-Video Visibility (`src/bb_agent/doctor.clj`):**
   - `check-social-video-health` counts `:queued`, `:sending`, `:unconfirmed`, and `:failed` jobs and warns whenever `sending > 0` or `queued > 0`.
3. **9-Kernel Observability & Chat Parity (`blood_doctor`, `blood_bench`, `blood_health_watch`, `blood_chat`):**
   - Added `:include-all-kernels?` and per-kernel flags across all 9 native Blood binaries, plus `/blood coords|search|stats|lex`.
4. **Tier-1 Blood LLM Tools (`tool/blood.clj`, `tool/blood_schema.clj`, `tools.clj`, `tool.clj`):**
   - Exposed `blood_coords`, `blood_file_search`, `blood_usage_stats`, and `blood_shell_lexer` in `optional-tools` (auto-enabled under `:tools/enable-optional :all`).
5. **Roster & Beads Closure (`unit_runner.clj`, `.beads/tasks.edn`):**
   - Added missing `(:require ...)` entries for `reliability-sla-test` and `bloodbender-wire-test`, rostered all 3 new suites, and closed `bd-363e`, `bd-40e6`, and `bd-b25b` (`0` open Beads).

## Verification

- `bb social-video:test` (`33` tests / `237` assertions PASS, absence-gated), `blood_nine_kernel_parity_test` (`14/125`), `doctor_social_video_test` (`4/21`), `tool_blood_tier1_test` (`120/1,278` combined blood tool suites).
- `bb test-roster` (`0` ghosts, `0` run-but-not-required, `0` unparsed), `bb lint` (`0` errors, `0` warnings), `bb test:fast` PASS, `bb doctor` `:docs-drift` `[OK]`, `bb certify` **`100/100 (Grade A+)`**.
