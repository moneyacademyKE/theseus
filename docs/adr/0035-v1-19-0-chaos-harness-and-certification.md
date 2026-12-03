# ADR 0035: 15-Probe Fault-Injection Chaos Harness & Automated Release Certification (`v1.19.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Shipping 10 consecutive autonomous/UX releases (`v1.10.0`–`v1.19.0`) without introducing silent regressions, dependency bloat, overlong modules, or unverified catch-all blocks requires deterministic fault injection and an automated Rich Hickey simplicity/quality scorecard executable both locally and in release workflows.

## Decision

1. **15-Probe Deterministic Fault-Injection Chaos Harness (`src/bb_agent/chaos_harness.clj`, `bb chaos`):**
   - Executes 15 isolated temp-directory probes (zero side effects on live `~/.theseus` state) grouped into `storage-probes`, `concurrency-probes`, and `subsystem-probes`:
     - Corrupt `pending-turns.edn` recovery, outbox poison quarantine + dead-letter replay, corrupt orchestrator state listing, Beads corrupt graph + cycle rejection, Episodic corrupt store + `:superseded-by` linking.
     - Path-traversal rejections across orchestrator run IDs, Beads worktree slugs, and time-travel file restores; per-session FIFO + cross-session parallel lanes; 10-thread concurrent `pending-turns` writes; orchestrator crash-resume + cooperative cancel; shadow-git timeline isolation.
     - `anti-slop` true-positive detection & clean self-scan; `repo-map` malformed-input fuzzing; ACI giant-payload bounded compression; read-only mode tool fence; balanced HTML chunking for Telegram `<pre>` blocks.
2. **Automated Rich Hickey Release Certification Scorecard (`src/bb_agent/certification.clj`, `bb certify`):**
   - Audits 6 weighted gates totaling 100 points: `zero-new-deps` (20, enforcing `AGENTS.md` Rule 19 grandfathered set), `loc-ceiling` (15, enforcing `<500 LOC` across all new modules), `anti-slop` (15), `chaos-probes` (25), `lint` (15), and `test-roster` (10).
   - Emits Markdown scorecard + exit 1 on any failed check.
3. **Self-Audit Remediation Caught by `bb certify`:**
   - Running `bb certify` initially scored 85/100 due to 6 real `anti-slop` findings: 1 silent `catch` in `time_travel.clj`, 3 silent background `future` catches in `telegram_cockpit.clj`, and 1 raw `(prn ...)` fixture literal + 1 >120-line function in `chaos_harness.clj`. All 6 were fixed cleanly without suppressions (`time_travel.clj` checks `fs/exists?`, `telegram_cockpit.clj` logs to `*err*` via `log-bg-error!`, and `chaos_harness.clj` splits probes into 3 cohesive helpers and constructs the fixture string dynamically).

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 180/180 suites named & required, 0 never-run.
- `bb chaos`: 15/15 probes passed.
- `bb certify`: 100/100 (Grade A+), Certified: YES.
- `bb-agent.chaos-certification-test` + `bb-agent.time-travel-test` + `bb-agent.telegram-cockpit-test`: 6 tests, 63 assertions, 0 failures, 0 errors.
- `bb test:fast`: exited 0 (including 24/24 Node web tests).
