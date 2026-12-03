# ADR 0027: Structural Repo Map & Context Intelligence (`v1.11.0`)

- **Status:** Accepted
- **Date:** 2026-12-03

## Context

Long-horizon tasks burn tokens reading files sequentially and suffer from stale tool logs and duplicate `read_file` payloads lingering in context.

## Decision

Add `src/bb_agent/repo_map.clj` (zero new dependencies) providing:
- Multi-language symbol extractors (Clojure/Babashka, JS/ESM, TypeScript, Rust, Go, Python, Shell, Markdown).
- Dependency edge extraction (`:require`, ESM `from '...'`), reverse-edge in-degree, PageRank-lite hub scoring, git recency boost, query boosting, and test-to-source pairing (`find-related-tests`).
- mtime-keyed index cache, token-budgeted compact tree rendering (`render-repo-map`), duplicate read deduplication (`dedupe-file-reads`), and stale tool-output age-decay pruning (`prune-stale-tool-outputs`).
- Wired `repo_map` as a cacheable, safe-auto read-only tool (`tools.clj`, `tool.clj`, `tool/common.clj`, `core.clj`) and CLI task `bb repo-map`.

## Verification

- `bb lint`: 0 errors, 0 warnings.
- `bb test-roster`: 173/173 suites named & required, 0 never-run.
- `bb-agent.repo-map-test` + `bb-agent.tool-name-heal-test`: 5 tests, 33 assertions, 0 failures, 0 errors.
