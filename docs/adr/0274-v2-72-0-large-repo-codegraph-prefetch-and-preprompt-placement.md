# ADR 0274 — Large-Repo Turn-0 CodeGraph Impact, Transitive Dep BFS, & Pre-Prompt Placement (`v2.72.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.72.0`

## Context

In larger repositories (`> 12` source files), small-repo prefetch does not fire, and `init-pf-block` was appended after the user prompt in `core.clj`.

## Decision

1. Extend `src/bb_agent/prefetch.clj` with CodeGraph `impact` resolution on qualified symbols (`ns/var`), 5-hop transitive `:require` BFS from explicitly named `.clj` files, and exhaustive uppercase marker scans (`SEC-TODO`, `PERF-TODO`, `FIXME`, `TODO`).
2. Place Turn-0 system context (`init-cm-block`, `init-pf-block`, and directives) *before* the user message in `src/bb_agent/core.clj`.
