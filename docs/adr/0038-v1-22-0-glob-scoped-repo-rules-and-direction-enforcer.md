# ADR 0038: Glob-Scoped Repo Rules & Architectural Direction Enforcer (`v1.22.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Always-on monolithic instruction bundles cause cross-module noise and token bloat (e.g. injecting CSS/DOM discipline into backend SQL tasks). Cursor-style `.mdc` glob-scoping plus hierarchical `AGENTS.md`/`DESIGN.md` lookup keeps only relevant guidance in-context while enforcing project direction constraints mechanically.

## Decision

1. **Zero-Dependency YAML-Frontmatter Parser & Discovery (`src/bb_agent/rules.clj`):**
   - `parse-rule-file` extracts `description`, `globs` (scalar/list), `alwaysApply`, `priority`, `mode`, and `forbid`.
   - `discover-rules` collects `.theseus/rules/*.{md,mdc}`, `.cursor/rules/*.{md,mdc}`, and hierarchical `DESIGN.md`/`AGENTS.md`/`CLAUDE.md` from active file directories up to workspace root.
2. **Token-Budgeted Rule Compiler & Direction Checker:**
   - `compile-rules-for-files` deduplicates by SHA-256 hash, sorts by descending priority, packs under `:max-tokens`, and emits a deterministic bundle fingerprint.
   - `check-direction-compliance` scans candidate edits against matched `:forbid` patterns with exact line numbers.
3. **CLI, Chat & HTTP API Wiring:**
   - Added `bb rules` CLI (`bb.edn`), `/rules` command (`telegram_intake.clj`), and `GET /api/rules` (`web_routes.clj`, `web.clj`).

## Verification

- Red/Green TDD (`bb-agent.rules-test`): 3 tests, 18 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/rules.clj test/bb_agent/rules_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 183/183, 0 never-run.
