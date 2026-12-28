# ADR 0324 — BloodUnison Persistent REPL (`0.04–0.12 ms` Warm Eval): Maps, Host I/O Built-ins & `(require :reload)` (`v2.122.0`)

- **Date:** 2026-12-29
- **Status:** Accepted & Shipped (`v2.122.0`)
- **Context:** Following the `bloodunison` vs Babashka REPL gap analysis, `bloodunison` already shipped an in-process S-expression Lisp with Hindley-Milner type inference and SHA-256 content-addressed definitions (`4.27 ms` cold start), but lacked immutable maps, host I/O built-ins, `(require :reload)`, multi-line reading, `:undo`, and a streaming NDJSON wire mode for persistent sub-millisecond evaluation from Theseus.

## Decision

1. **First-Class Immutable Maps (`/Users/moe/bloodunison/maps.blood`, `eval.blood`):** Added `Value.VMap(Vec<MapEntry>)` and 10 map builtins (`map-empty`, `map-assoc`, `map-get`, `map-get-or`, `map-dissoc`, `map-keys`, `map-vals`, `map-has?`, `map-merge`, `len`).
2. **Host I/O Built-ins (`host_io.blood`, `eval_host.blood`):** Added `read-file` (4 MB bounded), `write-file`, `file-exists?`, `list-dir`, `env-get`, and `shell` (returning `VMap` `{exit, out, err}`), cleanly separated from pure `eval.blood` so VM tests remain 100% host-free.
3. **`(require :reload)`, `:undo` & Streaming `--json` NDJSON (`repl_ext.blood`, `repl.blood`, `main.blood`):** Added `(require "path.bu")` / `(require "path.bu" :reload)`, `:load`, `:reload`, `:vars`, O(1) `:undo`, `:reset`, `:help`, `:quit`, multi-line balanced-paren accumulation, and streaming `Stdio.read_in_max` NDJSON I/O. Fixed negative type-var `integer_overflow` in `type_pretty.blood`.
4. **Theseus Adapter (`src/bb_agent/blood_unison_repl.clj`, `bb blood:unison-repl`):** Added persistent `start-repl!` / `send-line!` / `stop-repl!` + batch `eval-session!` over `bloodunison repl --json`.

## Live Measured Receipts

- `(map-get m "b")` → `2` in **`0.11 ms`**; `(len m)` → `2` in **`0.08 ms`**
- `(read-file path)` → **`0.10 ms`**; `(map-get (shell "echo hi-from-shell") "out")` → **`3.60 ms`**
- `(require "math.bu")` → **`0.12 ms`**; `(bump 5)` → `15` in **`0.06 ms`**
- `(require "math.bu" :reload)` → **`0.12 ms`**; `(bump 5)` → `105` in **`0.06 ms`**
- `:undo` → **`0.04 ms`**; `(bump 5)` → `15` in **`0.04 ms`**
- `blood check` PASS, `27/27` Blood VM tests PASS, `bb-agent.blood-unison-repl-test` `6/56` PASS, `bb lint` `0/0`, `bb test-roster` `382/382`, `bb certify` **`100/100 (Grade A+)`**.
