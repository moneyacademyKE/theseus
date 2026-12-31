# ADR 0348 — Wave 10 In-Process Blood `--cdylib` Fleet (23 Native Engines): `what_changed`, `edit_match`, and `skill_parse` (`v2.160.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.160.0`)
- **Builds On:** ADR 0342–0347 (`v2.154.0`–`v2.159.0`)

## Context

After reaching the 20-engine milestone in Wave 9 (`v2.159.0`), three high-frequency pure-Clojure text/matching loops remained hot in Babashka SCI:
1. `what_changed/outline` — 18 regexes per bullet across 377 releases (5,173 lines) of `CHANGELOG.md`.
2. `tool.file-edit/{fuzzy-line-matches,nearest-line-hint}` — O(N·M) trimmed-line window scan + token-overlap scan over full source files on non-exact `edit_file` calls.
3. `skill/path-matches-glob?` — recompiles a fresh Java regex via `glob->regex` on every `write_file`/`edit_file` path check against every skill glob (plus `skill/parse-skill` frontmatter parsing).

## Decision

Build three brand-new native arm64 `--release --emit cdylib` Blood engines, expanding the in-process `babashka.ffi 0.2.4` fleet to **23 native engines** with zero new `bb.edn` dependencies:

1. **`libblood_what_changed.dylib` (`197K`)** — native `blood_what_changed_outline` wired into `src/bb_agent/what_changed.clj` via `src/bb_agent/blood_what_changed.clj` (`outline-clj` fallback).
2. **`libblood_edit_match.dylib` (`164K`)** — fused `blood_edit_fuzzy_match` (FNV-1a hashed line windows + token-overlap `nearest_line`) wired into `src/bb_agent/tool/file_edit.clj` via `src/bb_agent/blood_edit_match.clj`.
3. **`libblood_skill_parse.dylib` (`180K`)** — zero-heap Thompson NFA `@budget(max_heap_allocs: 0)` `blood_skill_glob_match` (`u64` 1/0) + `blood_skill_parse`, wired into `src/bb_agent/skill.clj` via `src/bb_agent/blood_skill_parse.clj`.

## Measured Verification Receipts

| Engine | Shared Library | FFI Latency | Clojure Baseline | Speedup | Parity Proof |
| :--- | :--- | :---: | :---: | :---: | :--- |
| `blood-what-changed` | `libblood_what_changed.dylib` (`197K`) | `24.38 ms/pass` (377 rels) | `122.17 ms/pass` | **5.01×** | **377/377 releases of `CHANGELOG.md`, 0 mismatches** |
| `blood-edit-match` | `libblood_edit_match.dylib` (`164K`) | `0.559 ms/op` (`core.clj`) | `6.584 ms/op` | **11.78×–16.12×** | 26 parity cases including `core.clj` |
| `blood-skill-parse` (`glob`) | `libblood_skill_parse.dylib` (`180K`) | `0.003 ms/call` | `0.161 ms/call` | **46.29×** | 49/49 glob edge cases, zero-heap NFA |
| `blood-skill-parse` (`parse`) | `libblood_skill_parse.dylib` (`180K`) | `0.128 ms/call` | `0.085 ms/call` | **0.67×** (honest note: JSON body roundtrip; cached in `skill-file-cache`) | **110/110 real `SKILL.md` files, 0 mismatches** |

## Consequences

- Theseus now operates **23 in-process native arm64 Blood `.dylib` engines** with zero new `bb.edn` dependencies.
- Empirically confirmed an architectural boundary: zero-copy `u64` and structured-metadata FFI calls win by `5×–267×`, whereas passing large untouched markdown bodies back through JSON serialization (`parse-skill` at `0.67×`) does not beat in-JVM substring slicing.
- Test roster grows from `438 → 441` (`0` never-run, `0` ghost, `0` run-but-not-required).
