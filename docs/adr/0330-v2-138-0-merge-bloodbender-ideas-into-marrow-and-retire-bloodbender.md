# ADR 0330 — Merge Bloodbender Ideas into Marrow & Retire Bloodbender (`v2.138.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.138.0`)
- **Supersedes:** ADR 0317 (`bb blood:repl` → `bloodbender`)
- **Context:** Theseus carried two overlapping Blood-family REPLs: `bloodbender` (`v0.50.0`, Clojure wrapper shelling out to `blood` per turn at `~62 ms+` with a `55 KB` custom TTY editor) and **Marrow** inside `/Users/moe/bloodunison` (`0.04–0.16 ms` persistent in-process evaluator with linearity, `:xray`, `needs[S]>` suspension, `:fork`, and content-addressed hashes).

## Decision

1. **Absorb Bloodbender's five winning ideas into Marrow (`/Users/moe/bloodunison` `0b3adad4`, `561/561` native tests / `488/488` VM tests):**
   - `:doc <sym>` (type via `repl_type_display`, SHA-256 hash, linearity, provenance)
   - `:where <sym>` (file or `<session>` provenance + hash)
   - `:callers <sym>` (in-memory AST reference walk across session/codebase definitions)
   - `:load <file>` (loads `.bu` definitions into live Marrow state and records file provenance)
   - `:break [sym]` / `:breaks` / `:unbreak [sym]` (transitive AST breakpoint hit tracing)
   - `bloodunison marrow [--json | -e <expr> | --version | --help]` (NDJSON streaming & one-shot CLI)
   - Deliberately dropped Bloodbender's subprocess workarounds (`:engine`), removed `:bench`/`:time`, and `55 KB` raw-TTY ANSI painter (`editor.clj`).
2. **Retire Bloodbender cleanly:**
   - Replaced `src/bb_agent/bloodbender.clj` and `test/bb_agent/bloodbender_wire_test.clj` with `src/bb_agent/blood_marrow.clj` and `test/bb_agent/blood_marrow_wire_test.clj` (`unit_runner.clj` updated, `416/416`).
   - Rewired `bb blood:repl` in `bb.edn` to delegate to `bloodunison marrow` (preserving `BLOOD_REPL_LEGACY` / `BLOOD_REPL_HISTORY` / `BLOOD_REPL_SESSION` fallback to built-in `blood_repl.clj`).
   - Removed `/Users/moe/.local/bin/bloodbender` shim and added `/Users/moe/bloodbender/RETIRED.md` (`64499d8`, preserving full git history).

## Verification

- `/Users/moe/bloodunison`: `blood check` OK, `blood test --engine vm` (`488/488`), native `blood test` (`561/561`), `blood build --release` OK, installed `/Users/moe/.local/bin/bloodunison`.
- Live smoke: `bb blood:repl "(+ 20 22)"` → `42`; `bloodunison marrow --json` NDJSON verified.
- `bb lint` (`0/0`), `bb test-roster` (`416/416`), `bb doctor` `:docs-drift` `[OK]` (`318` ADRs), `bb certify` **`100/100 (Grade A+)`**.
