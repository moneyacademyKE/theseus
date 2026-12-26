# ADR 0276 — Generic Project `AGENTS.md` Turn-0 Prefetch & Active-Stream Timeout Decoupling (`v2.74.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.74.0`

## Context

When working inside external repositories (or generating large files in unfamiliar languages), two general harness gaps caused unnecessary orientation calls and premature stream aborts:
1. `prefetch.clj` ignored `cwd/AGENTS.md` in external workspaces, forcing manual reads of repository rules and conventions.
2. `provider.clj` used `:timeout-ms` (`120s`) directly as the total HTTP timeout on streaming requests, clipping long actively-streaming codegen even when tokens were still arriving well within `adaptive-stream-idle-timeout-ms`.

## Decision

1. **Generic `cwd/AGENTS.md` Turn-0 Loader (`src/bb_agent/prefetch.clj`):** When `cwd` differs from `(config/home)` and `cwd/AGENTS.md` exists, include it (bounded at `4000` chars) in `prefetch-block`.
2. **Active-Stream Timeout Decoupling (`src/bb_agent/provider.clj`):** Add `stream-request-timeout-ms` scaling streaming HTTP `:timeout` to `max(effective-timeout-ms, 3 * adaptive-stream-idle-timeout-ms)` (preserving explicit `:stream-total-timeout-ms` and short `<10s` test timeouts), while silent/stalled streams still abort at `adaptive-stream-idle-timeout-ms`.

## Consequences

- External repositories automatically surface their own `AGENTS.md` rules on Turn 0 with zero language-specific hardcoding.
- Long actively-streaming generations no longer fail at `120s` while tokens are actively arriving.
