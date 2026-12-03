# ADR 0044: Web Deck Agent Canvas — Beads Kanban, Context Meter & Review Queue (`v1.28.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Shipping backend APIs for Beads DAGs, 7-slot Context/Cache budgets, Review Queues, Hooks, Policy, Recipes, and Swarm Blackboards creates an operator gap until surfaced visually in Web Deck without introducing build tooling or unsafe `innerHTML` templating.

## Decision

1. **Vanilla ES Module (`web/js/agent-canvas.js`):**
   - Renders `#canvas-dialog` (opened via HUD `Canvas` button, Command Palette `Open Agent Canvas`, or `g a` chord — guarded by `isEditableTarget` and clearing `focus-mode` per `AGENTS.md` Rule 21).
   - Provides 4 tabbed operational surfaces over existing `/api/*` endpoints using pure `document.createElement` + `textContent`:
     1. **Beads Kanban:** 4-column board (`Ready`, `In Progress`, `Blocked`, `Done`) + quick-add form + one-click `Mark Done`.
     2. **Context & Cache:** 7-slot proportional meter, prompt-cache stability badge, Rot Health score, and turn savings %.
     3. **Review Queue:** Pending change packets with risk score and Approve / Reject actions.
     4. **Control Plane:** Live cards for Lifecycle Hooks, Permission Policy, Typed Recipes (one-click dry-run plan), and Swarm Blackboard lease sweep.
   - Polls on a 7-second interval paused when dialog is closed or `document.hidden` is true, inheriting `Cache-Control: no-store, no-cache, must-revalidate, max-age=0`.

## Verification

- Red/Green TDD (`node --test test/web/shell.test.mjs`): 17/17 tests passing.
- `bb scripts/check_web_graph.bb`: 23 JS files, 0 violations.
- `bb lint`: 0 errors, 0 warnings; `bb test:fast`: exit 0; `e2e.web-test`: 0 failures, 0 errors.
