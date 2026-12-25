# ADR 0264: Complete Code Mode Cheat-Sheet (Tier-1 Workhorses & Tier-2 Specialist Index) (`v2.62.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.62.0`)

## Context

An audit of all 37 registered tools in `tools/definitions` against `codemode-prompt-block` (`workflow_helpers.clj`) showed 22 tools omitted — including high-frequency workhorses (`telegram_send_file`, `job_output`, `job_kill`, `repo_map`, `git_log`, `session_search`, `read_session_turns`, `web_search`, `browser_read`, `spawn_subagent`), forcing models to burn `discover_tools` / `t/help` round-trips mid-turn.

## Decision

Add compact signatures for all 10 Tier-1 workhorses plus a 1-line index naming the 10 Tier-2 specialist tools (`tg_userbot`, `telegram_media`, `telegram_poll`, `generate_image`, `episodic_memory`, `taste_profile`, `query_graph`, `run_recipe`, `bb_eval`, `a2a_task`), deliberately omitting retired `web_send_file` and duplicate `beads_task`.

## Consequences

- `codemode-prompt-block` stays compact (`<2,700` chars — ~93% smaller than `:classic` mode's `36,987` chars) while covering 35/35 active tools without discovery round-trips.
