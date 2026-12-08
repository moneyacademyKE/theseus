# ADR 0118 — Opt-In Lazy Tool Schemas (`:tools/lazy?`), Provenance-Tagged Memory & Hybrid Reversibility × Confidence Gate (`v1.102.0`)

- **Status:** Accepted
- **Date:** 2026-12-08
- **Pillar:** B — Core Coding-Agent Effectiveness & Epistemic Hygiene
- **Follows:** [ADR 0117](0117-v1-101-0-brainfile-disciplines-p0-p1.md)

## Context

Completes the final 2 **P2** disciplines identified in the researched harness brainfiles audit (`harness_brainfiles_missed_ideas.md`):
1. **On-Demand Lazy Tool Schemas (`:tools/lazy? true`):** Extends the existing `discover_tools` mechanism in `bb-agent.tools` so deployments opting into `:tools/lazy? true` ship only the 9 core coding tools (`read_file`, `write_file`, `edit_file`, `search`, `list_files`, `shell`, `git_status`, `git_diff`, `git_log`) + `discover_tools` on turn 1, cutting schema token overhead by >50% while unlocking any extended tool (`run_workflow`, `beads_task`, `spawn_subagent`, `episodic_memory`, etc.) on demand.
2. **Provenance-Tagged Memory & Hybrid Reversibility × Confidence Gate:** Adds `:memory/src` and `:memory/conf` (`:high` | `:medium` | `:low`) to `bb-agent.memory` with confidence-weighted recall ranking, plus `approval/classify-reversibility` and `approval/hybrid-gate-decision` enforcing OpenCrabs's 3-class reversibility × confidence policy.

## Rich Hickey Gap Analysis

| Capability | OpenCrabs | Theseus `v1.101.0` | Theseus `v1.102.0` |
|---|---|---|---|
| Lazy tool schema loading | `[agent] lazy_tools = true` + `tool_search` | Only 3 `optional-tools` deferred | Full `:tools/lazy? true` deferring all non-core tools behind `discover_tools` (default `false`, 0 regressions) |
| Memory provenance & confidence | `(src: ..., conf: h\|m\|l)` | Raw/curated only | `:memory/src` + `:memory/conf` persisted & ranked in `search-memories` |
| Hybrid action gating | 3 reversibility classes × confidence | Binary approval modes | `approval/classify-reversibility` + `approval/hybrid-gate-decision` (irreversibles always `:confirm`) |

## Verification Plan

1. Red/Green TDD in `test/bb_agent/v1102_lazy_tools_provenance_hybrid_gate_test.clj`.
2. Register in `bb.edn` (`test-roster` 267/267), register `:tools/lazy?` in `doctor/known-config-keys`, and expand `bb chaos` (`170` → `172` probes).
3. Full bare verification sweep + `bb certify` (`100/100` Grade `A+`) + live atomic deploy.
