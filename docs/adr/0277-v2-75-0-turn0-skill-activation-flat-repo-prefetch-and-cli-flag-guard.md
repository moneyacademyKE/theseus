# ADR 0277 — Turn-0 Skill Auto-Activation, Flat-Repo/Polyglot Prefetch, Anti-Amnesia Tool Window, & CLI Flag Guard (`v2.75.0`)

- **Date:** 2026-12-26
- **Status:** Accepted
- **Version:** `v2.75.0`

## Context

Live dogfooding of `theseus v2.74.0` on a multi-file cross-repo editing task exposed four distinct, compounding failure classes in a single 9-minute, 22-tool-call run that ended in `:stagnant-clock` with zero edits:

1. **Skill blindness on Turn 0:** `core.clj` injected only 1-line skill summaries (`skills-summary`); installed skills without `globs:` frontmatter were never auto-loaded, causing 11 redundant CLI doc/guide lookups.
2. **Polyglot & flat-repo prefetch gaps:** `prefetch.clj` omitted `.erl` and other common source extensions from `path-token-re`/`text-exts`, and skipped small-repo sibling prefetching whenever a repo had no `src/` subdirectory.
3. **Mid-turn tool-output amnesia:** `live-tool-keep-recent = 6` pruned Round-1 file reads mid-turn, forcing the model to re-read the same files 2–4× in a loop.
4. **Silent CLI flag swallowing:** `cli_agent.clj` only recognized `--thread` and silently concatenated unrecognized `--flag` tokens (e.g. `--session`) into the prompt string on the stale `default` session.

## Decision

1. Add `skill/match-skills-for-context` (`src/bb_agent/skill.clj`) and inject up to 2 matched skills (`<= 8 KB` each) into the immutable Turn-0 prefetch block (`src/bb_agent/prefetch.clj`).
2. Expand `prefetch.clj`'s source extension set and extend small-repo sibling prefetching (`<= 12` files) to flat root-level repos when `src/` is absent; raise `max-block-chars` to `36000` to fit active skills alongside prefetched files without truncation.
3. Raise `live-tool-keep-recent` in `src/bb_agent/core.clj` from `6` to `14` while preserving overflow-recovery pruning (`2`).
4. Accept `--session` as an alias for `--thread` in `src/bb_agent/cli_agent.clj` and reject unknown leading `--flag` tokens with exit code `2`.

## Consequences

- Zero language-specific hardcoding; works for every installed skill and polyglot repository.
- Turn-0 context remains pinned in the immutable prefix (zero KV-cache churn).
- Multi-step engineering turns retain their working set without re-read amnesia loops.
