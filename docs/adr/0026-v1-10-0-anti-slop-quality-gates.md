# ADR 0026: Anti-Slop Mechanical Quality Gates (`v1.10.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Autonomous agent loops can silently emit AI slop (placeholders, stub bodies, ellipsis leaks, swallowed catches, debug prints, hardcoded secrets/paths, assertion weakening, suppression additions, and unbacked "all tests pass" claims).

## Decision

Add `src/bb_agent/anti_slop.clj` (zero new dependencies) providing 15 per-file slop detectors (with `anti-slop:allow <rule>` inline pragmas), 7 diff & claim-verification gates, weighted scoring (`0-100`), targeted self-heal `remediation-prompt`, CLI `bb anti-slop`, chat `/antislop [paths...]`, and `:anti-slop?` integration inside `orchestrator.clj`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 172/172 suites named & required, 0 never-run.
- `bb-agent.anti-slop-test` + `bb-agent.orchestrator-test`: 13 tests, 69 assertions, 0 failures, 0 errors.
- Self-audit `bb anti-slop src/bb_agent/anti_slop.clj`: PASS (score=0/100, 0 findings).
