# ADR 0039: 7-Slot Context Budget, Prompt-Cache Stability & Rot Guard (`v1.23.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Multi-turn coding loops fail economically and cognitively for two orthogonal reasons: (1) volatile metadata leaked into prompt prefixes busts provider prompt-cache discounts, and (2) context rot accumulates duplicate file reads and stale tool output past ~35% window fill.

## Decision

1. **7-Slot Accounting & Economics (`src/bb_agent/context_budget.clj`):**
   - Accounts tokens & shares across `:system`, `:rules`, `:tools`, `:repo-map`, `:memory`, `:history`, `:scratchpad`, and estimates warm-cache vs cold-input turn cost (`estimate-turn-cost`).
2. **Prefix Fingerprinting & Cache-Buster Detection:**
   - Computes SHA-256 `prefix-fingerprint` across the 4 static prefix slots and flags ISO timestamps, UUIDs, and turn/attempt counters inside those slots (`detect-cache-busters`).
3. **Lazy Tool Projection & Rot Guard:**
   - Compresses inactive tools via `project-tool-catalog`, computes a 0–100 `rot-health-score` (`:healthy`/`:warning`/`:critical`), and generates unpinned `plan-evictions`.
   - Wired `bb context-budget`, `/budget`, and `GET /api/context-budget`.

## Verification

- Red/Green TDD (`bb-agent.context-budget-test`): 3 tests, 16 assertions, 0 failures, 0 errors.
- `bb anti-slop src/bb_agent/context_budget.clj test/bb_agent/context_budget_test.clj`: PASS (0/100).
- `bb lint`: 0 errors, 0 warnings; `bb test-roster`: 184/184, 0 never-run.
