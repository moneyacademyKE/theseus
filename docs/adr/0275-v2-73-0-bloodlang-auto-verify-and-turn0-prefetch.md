# ADR 0275 — Bloodlang Transpilation Support: Inline `write_file :verify_cmd`, Auto `blood test`, & Blood v0.0.23 Turn-0 Prefetch (`v2.73.0`)

- **Status:** Accepted
- **Date:** 2026-12-26
- **Release:** `v2.73.0`

## Context

Driving Theseus to transpile Gleamunison (`/Users/moe/gleamunison`) into native Bloodlang `v0.0.23` (`/Users/moe/bloodunison`) via Karpathy Autoresearch (`scripts/hillclimb_transpile.clj`) showed `52` baseline tool calls (`mean = 17.33`, `8m51s`) due to:

1. `prefetch.clj` ignored `.gleam` and `.blood` extensions and sibling `.blood` files, forcing repeated orientation reads.
2. `write_file` lacked `:verify_cmd` and `:file` path fallback, doubling tool calls on every write + test cycle.
3. Blood `v0.0.23` syntax (`let` without `mut`, `.Some`/`.None`, `fails { E }`, `namespace`, no `impl`/`&self`) caused `shell` probing loops.

## Decision

1. **`src/bb_agent/tool/file_io.clj` & `src/bb_agent/workspace_tool_schemas.clj`:** Add inline `:verify_cmd` and `:file` fallback alias to `write_file!`, plus auto-`blood test` when writing `.blood` files inside a `package.blood` workspace.
2. **`src/bb_agent/tool/file_edit.clj`:** Auto-run `blood test` (via shared `resolve-verify-cmd` helper) on both single-file and batch `:files` edits touching `.blood` files inside a `package.blood` workspace.
3. **`src/bb_agent/prefetch.clj`:** Add `.gleam`/`.blood` extensions, sibling `.blood` auto-prefetch, and a compact Blood `v0.0.23` syntax card + working example when `package.blood` is present.

## Consequences

- Transpile benchmark dropped **52 → 15 tool calls (`3.47×` reduction**, `mean 17.33 → 5.00`), with `G2-elab-types` and `G3-effects` autonomously transpiled by Theseus into `/Users/moe/bloodunison` (`14/14` `blood test` PASS, `blood check` ok).
- Zero new dependencies; all touched files `<500 LOC`.
