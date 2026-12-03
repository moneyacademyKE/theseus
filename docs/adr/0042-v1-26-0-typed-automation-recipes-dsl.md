# ADR 0042: Typed Automation Recipes & Parameterized Workflow DSL (`v1.26.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Block Goose recipes and similar operator workflows turn repetitive engineering procedures into inspectable, parameterized templates. Unvalidated string substitution risks shell injection and cryptic failures halfway through multi-step runs.

## Decision

1. **Typed EDN Recipe Compiler (`src/bb_agent/recipes.clj`):**
   - Validates parameters against `:string`, `:int`, `:bool`, `:enum`, `:default`, and `:required?`.
   - Applies POSIX single-quote `shell-escape` automatically when interpolating non-numeric/boolean parameters into `:shell` steps (`{{param}}`).
   - Dry-run `plan-recipe` compiles resolved steps without side effects.
2. **Composable Checkpointed Runner (`run-recipe!`):**
   - Executes `:shell`, `:check`, `:recipe` (with cycle guard), and `:note` steps supporting `:when`, `:retry`, and `:on-error` (`:halt`/`:continue`), persisting receipts under `state/recipe-runs/<run-id>.edn`.
   - Ships 4 built-in starter recipes (`release-preflight`, `slop-audit`, `security-sweep`, `health-snapshot`) + `.theseus/recipes/*.edn` discovery.
   - Wired `bb recipes` CLI (`bb.edn`), `/recipe` command (`telegram_intake.clj`), and `GET/POST /api/recipes` (`web_routes.clj`, `web.clj`).

## Verification

- Red/Green TDD (`bb-agent.recipes-test`): 3 tests, 14 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/recipes.clj test/bb_agent/recipes_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 187/187, 0 never-run.
