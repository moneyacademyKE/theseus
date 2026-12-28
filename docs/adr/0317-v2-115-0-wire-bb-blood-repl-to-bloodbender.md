# ADR 0317 — Delegate `bb blood:repl` to `bloodbender` with Graceful Built-In Fallback (`v2.115.0`)

**Date:** 2026-12-28
**Status:** Accepted

## Context

`bloodbender` (`~/.local/bin/bloodbender`, `0.40.0`) delivers 50+ verified Blood REPL capabilities (persistent transcripts, `:type`, `:doc`/`:sig`/`:callers`/`:info`/`:where`, `:context on` project namespace shadowing, `:break`/`:continue` `dbg` probes, `:watch`, `:fuzz`, `:trace`, `:time`, and a full readline-8.1 TTY editor with bracketed paste, `SIGWINCH`, and `-isig` Ctrl-C) that far exceed Theseus's minimal built-in `blood_repl.clj` loop.

## Decision

Add `src/bb_agent/bloodbender.clj` and wire `bb blood:repl` in `bb.edn` to delegate directly to `bloodbender` with inherited stdio (`:inherit`) whenever `bloodbender` is installed and no legacy override (`BLOOD_REPL_LEGACY`, `BLOOD_REPL_HISTORY`, `BLOOD_REPL_SESSION`) is set:
- Empty args → interactive `bloodbender`
- Flag args (`--version`, `--help`, `-e`, `--script`, …) → passed verbatim
- Bare expression(s) (e.g. `bb blood:repl "1 + 2"`) → `bloodbender -e "<expr>"`
- Absent binary or legacy env vars → falls back cleanly to `bb-agent.blood-repl` + `bb-agent.blood-repl-history`.

## Verification

- `bb blood:repl --version` → `bloodbender 0.40.0` (exit `0`)
- `bb blood:repl "1 + 2"` → `3` (exit `0`)
- `bb-agent.bloodbender-wire-test` + `bb-agent.blood-repl-cli-test` → PASS (`0` failures, `0` errors)
- `bb lint` → `errors: 0, warnings: 0`; `bb test:fast` → PASS; `bb doctor` `:docs-drift` → `[OK]`; `bb certify` → `100/100 (Grade A+)`.
