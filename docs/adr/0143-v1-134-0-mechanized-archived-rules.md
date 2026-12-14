# ADR 0143: Mechanize 7 High-Utility Archived Rules into Code (`v1.134.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.134.0`
- **Owner:** Moe

## Context

After pruning 38 zero-read prose pages into `brain/archive/knowledge-2026-12-14/`, we audited which archived principles were low-utility *as prose* precisely because they belong in **deterministic code**, not in prompt paragraphs. Three were already mechanized (`self-noise-boundary` in `rsi.clj`, `per-tool-permission` in `policy.clj`, and `episodic` recall caps/supersede in `episodic.clj`). Seven high-utility invariants were genuinely missing from code.

## Rich Hickey Gap Analysis

| # | Archived Rule | Before (Prose Only) | After (Code Seam) | Utility | Complexity | Trade-off |
|---|---|---|---|---|---|---|
| 1 | `stuck-phase-diagnosis` | `plan.clj` kept only `:fail-count` and latest error; retries repeated disproven fixes | Bounded `:fail-history` (last 5 attempts) persisted per step & rendered in `plan-state-block` | Very High | Low (~25 LOC) | Slight extra lines in `PLAN STATE` only when a step actually fails |
| 2 | `capability-manifests` (`may-touch`) | Plans had no write-scope guard; stray edits caught only via rollback | Optional `:may-touch` globs on `plan/init-plan!`, enforced fail-closed in `autonomy_wiring/pre-tool-check` | High | Low (~35 LOC) | Zero friction when `:may-touch` is omitted; strict when declared |
| 3 | `mcp-policy` (Code-Mode-only MCP) | `mcp_client/list-tools` accepted unlimited tools unchecked | Hard `:max-tools` gate (default `6`, overrideable via `:max-tools` / `:allow-per-operation?`) | High | Very Low (~15 LOC) | Refuses bloated per-operation MCPs unless caller explicitly opts in |
| 4 | `attempt-ledger` (record the zero) | `rsi_learn/fetch!` re-tried zero-output queries/absent READMEs at full price | `state/rsi/attempt-ledger.edn` records `:zero` attempts with TTL; skips fresh zeros unless `:force?` | High | Low (~40 LOC) | Needs explicit `:force? true` to override a fresh zero within TTL |
| 5 | `theme-dedup-at-propose` | `rsi_learn/propose!` deduped only exact heading & repo ID | Token-Jaccard theme dedup (`>= 0.45`) against `improvements.md` skips & attributes `:skipped-by-theme` | High | Low (~35 LOC) | Threshold tunable; avoids duplicate knowledge pages from sibling repos |
| 6 | `win-ledger` | `rsi/digest` tracked failures only, never verified wins | `rsi/wins-aggregate` groups ok turns by `[:turn/archetype :tools/mode]` with avg rounds/ms in digest | High | Low (~35 LOC) | Requires `:turn/archetype` & `:tools/mode` stamped on usage turn events |
| 7 | `lesson-recall-budget` + `source-revocation` | `brain/knowledge-index` had no quarantine filter or recall cap; no source revocation command | `brain/recall-lessons` caps pages & chars + hides `status: quarantined`; `knowledge/revoke-source!` tombstones & quarantines derived pages (`bb knowledge revoke`) | High | Medium (~75 LOC) | Quarantined pages remain on disk (reversible) but stop entering context |

## Decision

Implement all 7 mechanisms as pure, deterministic, zero-LLM-call data & guards with zero new dependencies, full Red/Green TDD (`test/bb_agent/mechanized_rules_test.clj`), and 3 new deterministic chaos probes (**223/223 probes**).

## Consequences

- Failed plan steps carry their full failure history into subsequent attempts.
- Plans declaring `:may-touch` fail closed before any out-of-scope file write occurs.
- External MCP servers exposing >6 tools are refused by default unless explicitly opted in.
- RSI scout/propose stops paying twice for zero-output queries and stops creating duplicate theme proposals.
- RSI digest measures verified wins alongside failures (giving empirical signal on `v1.131–v1.133`).
- Discredited knowledge sources can be revoked and quarantined in one command, and lesson recall is strictly budgeted.
