# ADR 0037: Declarative Permission Policy & Secret Leak Firewall (`v1.21.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Autonomous sessions need deterministic access-control boundaries that evaluate strictly in code (not LLM system prompts), enforce canonical workspace-root confinement against symlink/traversal escapes, and scan outbound payloads for accidentally echoed API credentials.

## Decision

1. **Precedence Engine & Sandbox Profiles (`src/bb_agent/policy.clj`):**
   - Evaluates `:deny > :ask > :allow` precedence over tool names, normalized paths, shell command regexes, and lowercase URL domains (`evaluate-action`).
   - Defines 4 named sandbox profiles (`:strict-readonly`, `:workspace-write`, `:autonomous-safe`, `:unrestricted`), persisted atomically per session via `set-profile!` / `get-profile`.
2. **Canonical Workspace Jail (`check-workspace-jail`):**
   - Resolves existing targets and deepest existing ancestors canonically (`fs/canonicalize`) to reject both `..` path traversal and symlink escapes outside the workspace root.
3. **Outbound Secret Firewall (`scan-secrets`, `record-audit!`):**
   - Detects OpenAI/Anthropic keys, GitHub tokens, AWS keys, Stripe secrets, Slack tokens, PEM private keys, and JWTs; redacts and records capped append-only audit receipts (`state/policy-audit.edn`).
   - Adds `audit-rules` shadow/conflict analyzer plus CLI `bb policy`, `/policy` command, and `GET/POST /api/policy`.

## Verification

- Red/Green TDD (`bb-agent.policy-test`): 4 tests, 19 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/policy.clj test/bb_agent/policy_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 182/182, 0 never-run.
