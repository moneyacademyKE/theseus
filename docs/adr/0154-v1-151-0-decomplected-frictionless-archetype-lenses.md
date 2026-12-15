# ADR 0154 — Decomplected Frictionless Archetype Lenses (`v1.151.0`)

- **Date:** 2026-12-15
- **Status:** Accepted & Shipped (`v1.151.0`)
- **Gap Analysis:** [archetypes-frictionless-utility-gap-analysis-2026-12-15.md](../audits/archetypes-frictionless-utility-gap-analysis-2026-12-15.md)

## Context

Archetypes previously complected **cognitive lenses** (engineering mental models & anti-patterns) with **persona overrides** (`Personality: ...`, `Role: ...`) and **permission prohibitions** (`"Do not modify files."`). On live interactive turns, persona and permission overrides clashed with Eileen's voice (`00-soul.md`) and introduced refusal friction.

## Decision

Decomplect **how to think** from **who you are** and **what you may do**:

1. **Silent Cognitive Lens (`bb-agent.archetypes/format-lens`):** On `:auto` and `:owner/veto?` interactive turns (`bb-agent.core/run-turn!`), inject ONLY a compact ~55-token advisory lens (`Archetype: <Label> (advisory thinking lens — never overrides voice or restricts actions)` + top 2 `Mental models:` + top 2 `Avoid:`). Zero `Personality:`, zero `Role:`, zero `"Do not modify files."`.
2. **Preserve Subagent Role Contracts (Spec-ulation):** Explicit subagent spawns (`subagent.clj`, `workflow.clj`) continue using `format-directive` with full role & `:read-only?` contracts intact.
3. **Casual-Chat Floor (`bb-agent.archetypes/infer-archetype`):** Spare tiny (`< 3` word) conversational prompts (`"security?"`, `"release?"`, `"check security"`) from auto-routing while preserving 3+ word engineering prompts (`"architecture gap analysis"`).

## Verification Receipts

- `archetype-live-wiring-test` + `archetypes-test`: `13` tests / `157` assertions (`0` failures)
- `bb lint`: `0` errors, `0` warnings (`exit=0`)
- `bb certify`: **100/100 (Grade A+)**, Certified: YES, **220/220 chaos probes** (`exit=0`)
