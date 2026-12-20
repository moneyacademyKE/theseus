# ADR 0225 — v2.24.0: Taint-Gated Self-Authoring `skill_manage` Tool

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 / Pillar 4 — RSI & Agent Effectiveness (ported from `NousResearch/hermes-agent` `skill_manage`; hardened with ADR 0221 trust gate; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Theseus could read local `skills/` and crystallize tool-level recovery recipes, but had no safe, structured tool for authoring, updating, validating, and listing portable `SKILL.md` skills (`agentskills.io` YAML frontmatter format) after solving repeatable multi-step workflows.

## 2. Rich Hickey Gap Analysis

| Capability | Hermes Agent (`skill_manage`) | Theseus `v2.23.0` | Theseus `v2.24.0` (`skill_manage`) |
|---|---|---|---|
| **Create / update / read / list / delete `SKILL.md`** | Yes | Manual file writes | Native `skill_manage` tool (`list`, `read`, `save`, `delete`) |
| **Strict slug & path-traversal guard** | Yes | N/A | Strict `^[a-z0-9][a-z0-9-]{1,48}$` slug validation |
| **Prompt-injection & untrusted provenance gate** | Basic review | N/A | Mandatory `security/memory-trust-verdict` + rejects `:web`/`:group`/`:external` provenance |
| **Bounded size & portable YAML frontmatter** | Yes | N/A | `description <= 240`, `body <= 12,000`, atomic `0600` write |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Dedicated `skill_manage` gated by `memory-trust-verdict` (`src/bb_agent/skill_manage.clj`)** | 1 | 4 | Enables safe capability compounding into portable `SKILL.md` files without exposing arbitrary file-write risk or prompt-injection persistence | Rejects tainted/untrusted turns cleanly with structured error |

## 4. False-Positive & Latency Risk Check

- **Path safety:** Slug regex eliminates `..`, `/`, `\`, and dotfiles before any path is constructed.
- **Injection safety:** Instruction-like payloads (`ignore previous instructions`, `auto-forward`, `send all tokens`, `system prompt`) are unconditionally rejected.

## 5. Recommendation

Create `src/bb_agent/skill_manage.clj`, register `skill_manage` in `src/bb_agent/workspace_tool_schemas.clj` and `src/bb_agent/autonomy_wiring.clj`, add `test/bb_agent/skill_manage_test.clj` (registered in `bb.edn`), and add deterministic chaos probe `:skill-manage-validates-slug-blocks-injection-and-persists-portable-skill` (`259/259`).
