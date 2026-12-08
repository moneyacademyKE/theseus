# ADR 0117 — Researched Harness Brainfile Disciplines Bundle: P0 + P1 (`v1.101.0`)

- **Status:** Accepted
- **Date:** 2026-12-08
- **Pillar:** B — Core Coding-Agent Effectiveness & Reliability

## Context

Auditing the live brainfiles and production telemetry of OpenCrabs (`SOUL.md`, `AGENTS.md`, `BOOT.md`, `CODE.md`, `SECURITY.md`, `TOOLS.md`, `HEARTBEAT.md`, `safety/brain_verify.toml`, `safety/ralph_loop.toml`, `rsi/proposals.toml`, `rsi/digest.md` with 145,577 events), Codex, and OpenCode surfaced 9 genuinely absent high-ROI disciplines in Theseus. This ADR ships the **7 P0 + P1 disciplines** as cohesive, zero-dependency Babashka modules wired directly into live execution seams (P2 follows in `v1.102.0`).

## Rich Hickey Gap Analysis

Benchmark bar: **OpenCrabs** (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20).

| # | Discipline | OpenCrabs | Theseus `v1.100.0` | Theseus `v1.101.0` |
|---|---|---|---|---|
| 1 | Brain-file anchor gate | `safety/brain_verify.toml` fail-closed gate | None | `bb-agent.brain-verify` wired into `tool/file` (`write_file`/`edit_file`) guarding H1 + `Owns:` headers under `<home>/brain/` |
| 2 | Live compaction retention probe | `AGENTS.md` post-compaction self-Q&A | `retention-report` test-only | Wired live in `compression/compress-session-turns!`: auto-recovers dropped `:files`/`:decisions` at 0 LLM cost |
| 3 | Phantom-tool sticky-swap | `phantom_sticky_swap` (1,582 events in digest) | Text-loop guard only | `truncation/phantom-tool-signal` + `core.clj` sticky failover via `loop-break/promote-next-fallback` |
| 4 | Ralph-loop criteria gate | `safety/ralph_loop.toml` (`downgrade`/`strict`) | `close-bead!` unconditionally `:done` | `beads/close-bead!` marks `:verification/status :uncertain` (or rejects in `:strict`) when criteria lack a `:witness` |
| 5 | 95% Wilson skill trust & quarantine | `skill_trust.sh` + `trust: quarantined` | None | `bb-agent.skill-trust` (pure Wilson lower bound, `record-outcome!`, `trust-report`) + `skill/parse-skill` `:trust` field |
| 6 | In-place schedule update | `prop_817bf2a3` | Delete + recreate only | `schedule/update-schedule!` atomic patch preserving ID & run-log history |
| 7 | Typed subagent role registry | `prop_2dc7f833` | Free-text prompt only | `subagent/role-presets` (`:reviewer`, `:tester`, `:architect`, `:researcher`, `:security-auditor`, `:release-manager`) with least-privilege `:read-only?` defaults |

### Complexity vs. Utility

All 7 items are small (~35–80 LOC each), pure-data-first, zero new `bb.edn` dependencies, and wired directly into existing live seams (`tool/file`, `compression`, `core`, `beads`, `skill`, `schedule`, `subagent`).

## Verification Plan

1. Red/Green TDD in `test/bb_agent/v1101_brainfile_disciplines_test.clj` (isolated temp `config/home`).
2. Register in `bb.edn` (`test-roster` 266/266) and add 2 deterministic chaos probes in `src/bb_agent/chaos_probes_v196.clj` (`168` → `170` probes).
3. Full bare verification sweep + `bb certify` (`100/100` Grade `A+`).
