# ADR 0124: Talk-Transcripts Agent Archetypes, Personalities, Skills & Persistent REPL Journal

- **Date:** 2026-12-13
- **Status:** Accepted
- **Sources:** `/Users/moe/theseus/references/talk-transcripts` (`matthiasn/talk-transcripts`, 55 transcripts across Rich Hickey, Stuart Halloway, Stuart Sierra, Alex Miller, Alan Kay, David Nolen, Guy Steele, Evan Czaplicki)

## Context

Theseus's `subagent/role-presets` previously consisted of 6 one-line directives with no distinct mental models, personalities, or user extensibility. Meanwhile, `modes.clj` overlays didn't steer `:code` or `:debug` into the `v1.110.0` RDD stack (`repl_eval` / `clj_edit`), `inspect {:kind "last-error"}` dropped nested exception `:via` chains, and successful `repl_eval` probes evaporated across session restarts and context compactions — missing Stuart Halloway's third RDD pillar (*"Save everything — a library of expressions"*).

## Decision

1. **Data-Driven Archetypes (`src/bb_agent/archetypes.clj`):**
   - Pure EDN registry of 9 talk-grounded archetypes (`:hammock-architect`, `:repl-scientist`, `:scientific-debugger`, `:component-architect`, `:spec-auditor`, `:dependency-steward`, `:dataflow-optimizer`, `:first-principles-scout`, `:security-auditor`) with `:label`, `:lineage`, `:read-only?`, `:mode`, `:personality`, `:mental-models`, `:anti-patterns`, and `:directive`.
   - Extensible via optional `<home>/archetypes.edn` (mirrors `modes.edn`).
   - Preserves all 6 legacy `subagent/role-presets` aliases (`:reviewer`, `:researcher`, `:security-auditor`, `:architect`, `:tester`, `:release-manager`) and exact `:read-only?` contracts (Rich Hickey's *Spec-ulation*: Accrete & Relax, never break).
   - Wired into `subagent.clj`, `tools.clj` (`spawn_subagent`), and `bb.edn` (`bb archetypes`).
2. **RDD Workflow Upgrades (`src/bb_agent/repl_ops.clj`, `repl.clj`, `modes.clj`, `tools.clj`):**
   - **Persistent REPL Expression Journal:** Successful `eval`/`reload`/`test`/`inspect` calls append compact entries to `<home>/state/repl-journal.edn` (bounded 200-entry ring via `atomic-io`), queryable via `repl_eval {:action "history" :limit N :query "..."}`.
   - **Structured `Throwable->map` on `inspect {:kind "last-error"}`:** Exposes full `:via` cause chain (`:type`, `:message`, `:data`), `:cause`, `:phase`, and bounded `:trace`.
   - **Talk-Grounded Mode Overlays:** Updated `:architect`, `:code`, `:debug`, and `:review` in `modes.clj`.
3. **On-Demand Skills (Zero Always-On Token Bloat):**
   - Added `/hammock-design`, `/scientific-debugging`, `/component-boundaries`, and `/agent-archetypes` under `/Users/moe/theseus/skills/`, and updated `/repl-driven-clojure` and `brain/knowledge/repl-driven-development.md`.

## Deliberately NOT Built

- No embedding/RAG index over the 55 transcripts (`rg` over `references/talk-transcripts` is exact and <20 ms; avoids `second-memory-substrate` anti-pattern).
- No transcript dumps into always-injected top-level `brain/*.md` (preserves context budget).

## Consequences

- Every `spawn_subagent` call can invoke sharp, lineage-grounded specialist personas with zero prompt boilerplate.
- Live REPL probes survive compactions and restarts via `repl_eval {:action "history"}`.
- Zero new dependencies; full backward compatibility with all existing tests and callers.
