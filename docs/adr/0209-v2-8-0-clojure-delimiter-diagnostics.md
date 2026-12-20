# ADR 0209 — v2.8.0: Lexical Clojure Delimiter Diagnostics & Caret Context in `parse-check-clojure`

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development)
- **Benchmark Bar:** OpenCrabs + `clojure-mcp` / `clj-paren-repair` delimiter diagnostics (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Probing `repl/parse-check-clojure` on the 3 classic LLM Clojure paren mistakes revealed that `edamame`'s `(ex-data e)` location metadata was discarded completely:
- Extra closing paren `(defn f [x] (+ x 1)))` returned `{:ok? false :error "Unmatched delimiter: )"}` with **no line number, no column, and no source snippet**.
- Missing closing paren returned `EOF while reading, expected ) to match ( at [1,1]` with **no numbered context** around the unclosed form.
- Because `write_file`, `edit_file`, `repl_eval`, `clj_edit`, `ast_tx`, and `sensor_loop` all gate on `repl/parse-check-clojure`, every delimiter miss forced an extra `read_file` round-trip (the classic "Paren Edit Death Loop").

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Raw Reader | External `clj-paren-repair` Hook | Theseus `v2.7.0` (`parse-check-clojure`) | Theseus `v2.8.0` (`clj_delims.clj` + `repl.clj`) |
|---|---|---|---|---|
| **Exact line:col on extra `)` / mismatch** | None / stacktrace | External binary | Missing (`ex-data` discarded) | Exact `:line`, `:col`, `:kind` (`:extra-close` / `:mismatch` / `:unclosed`) |
| **Numbered caret snippet (`^`)** | None | None | None | 3-line numbered window around error line with exact `^` column caret |
| **String / comment / char-literal awareness** | Reader | Parinfer | Reader only | Pure lexical stack scanner (`diagnose-delimiters`) skips `"..."`, `;...`, `\(`, `\space` |
| **Seam coverage** | Per-tool | PreToolUse hook | All 6 Clojure tools via `parse-check-clojure` | Single upgrade to `parse-check-clojure` enriches all 6 seams at once |
| **Latency & deps** | 0 ms | Subprocess (+30 ms) | <1 ms / 0 deps | <0.5 ms / 0 deps |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `src/bb_agent/clj_delims.clj` (~95 LOC)** | 2 | 5 | Zero-dependency lexical delimiter tracker + caret snippet formatter; keeps `repl.clj` at 499 LOC | Reports exact location & caret without silently rewriting code (preserves developer/agent intent and avoids parinfer indent-clobbering) |
| **Single-seam wiring in `repl/parse-check-clojure`** | 1 | 5 | Instantly enriches `repl_eval`, `write_file`, `edit_file`, `clj_edit`, `ast_tx`, and `sensor_loop` | Error string stays readable & compact (appends `at line L, col C` + 3-line caret block) |

## 4. False-Positive & Latency Risk Check

- **Zero happy-path overhead:** `clj_delims/enrich-parse-error` runs ONLY inside the `catch` branch when `edamame/parse-string-all` actually throws!
- **Latency:** Single-pass O(N) character scan over source on error (`<0.5 ms` for 500-LOC files).

## 5. Recommendation

Create `src/bb_agent/clj_delims.clj`, wire it into the `catch` branch of `repl/parse-check-clojure` (keeping `repl.clj` `< 500` LOC), add unit tests in `test/bb_agent/clj_delims_test.clj` (registered in `bb.edn`), and add deterministic chaos probe `:clj-delims-pinpoints-extra-unclosed-and-mismatched-delimiters` (`243/243`).
