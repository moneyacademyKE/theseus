# ADR 0260: Daily RSI Failure-Class Fixes — Smart Shell Timeouts, Structured Path/Grep Diagnostics, & `read_file` Normalization (`v2.58.0`)

- **Date:** 2026-12-25
- **Status:** Accepted & Verified (`v2.58.0`)

## Context

The Daily RSI digest (`state/rsi/digest.md`, 2026-12-25) surfaced four high-frequency recurring tool failure signatures:
- `shell:858a753bf0ab0a3d` (×569) & `shell:3703738a445d03af` (×296): `No such file or directory` and `grep`/`rg` exit-1 (0 matches) returned `nil` from `classify-shell-failure`.
- `shell:779bcf767653b128` (×66): Flat `60000ms` default shell timeout killed legitimate `bb test`/`bb certify`/`bb binary`/`yt-dlp`/`ffmpeg` runs when `:timeout-ms` was omitted.
- `read_file:fd4ce6531e118c1c` (×71) & `read_file:178d0272f11e8b32` (×48): `checked-read-path` failed on backtick-wrapped paths, `:line` suffixes copied from grep/stacktraces, and unambiguous Clojure `-`↔`_` filename mismatches (`code-graph.clj` vs `code_graph.clj`).

## Decision

1. **Extract `src/bb_agent/tool/shell_diag.clj` (`90 LOC`):** Moves `extract-failure-footprint` and `classify-shell-failure` out of `tool/process.clj` (shrinking `process.clj` from 497 → 454 LOC), adds `smart-default-timeout-ms` (`180000ms` for known build/test/certify/media verbs when `:timeout-ms` is omitted), and adds `:path-not-found` and `:grep-no-match` failure classes.
2. **Harden `checked-read-path` (`src/bb_agent/tool/path.clj`):** When a verbatim read path does not exist, safely normalize wrapping backticks/quotes, `file://`, and trailing `:LINE`/`:LINE-LINE` suffixes; for read-only `read_file` only, auto-resolve exact existing `-`↔`_` filename swaps (preserving `protected-secret-path?` and never auto-guessing on mutating `edit_file`/`write_file`).

## Consequences

- Eliminates false 60s foreground timeouts on build/test/media commands, removes wasted `read_file` round-trips on `-`↔`_` and `:line` copy-paste paths, and adds actionable hints for the top 865 shell failures.
- Zero new dependencies; all touched files `<500 LOC`.
