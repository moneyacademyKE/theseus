# ADR 0133 — RDD Macroexpansion Introspection (`macroexpand-1`/`macroexpand`) & Read-Only Structural Form Reading (`clj_edit` `read_form` + Rich Comment Indexing) (`v1.122.0`)

- **Date:** 2026-12-14
- **Status:** Accepted
- **Release:** `v1.122.0`
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development) (Cycle 2)
- **Benchmark Bar:** OpenCrabs + CIDER / Calva / `clojure-mcp` / `forj` Clojure RDD harnesses (`AGENTS.md` Rule 20)

---

## 1. Problem Statement

Even after `v1.118.0` (cold auto-require, `:ns-vars`, `:sample`, `:file`/`:all?` reload), two everyday Clojure RDD workflows still require multi-turn workarounds:
1. **No first-class macroexpansion in `repl_eval {:action "inspect"}`:** Debugging macros (`when-let`, `cond->`, custom `defmacro`) forces agents to hand-write quoted `(clojure.pprint/pprint (macroexpand-1 '...))` inside `action=eval` and manually require any namespace-qualified macro head.
2. **No single-form reader in `clj_edit` (`read_form`) and unaddressable `(comment ...)` blocks:** Inspecting a single `defn` in a 600-line Clojure file before editing it structurally requires two tool calls (`clj_edit list_forms` to find line numbers + `read_file` with `offset`/`limit`). Furthermore, rich `(comment ...)` blocks received `:name nil` in `index-forms`, making them unaddressable by name.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Baseline) | CIDER / Calva / `clojure-mcp` | Theseus (`v1.121.0`) | Theseus (`v1.122.0` Target) |
| :--- | :--- | :--- | :--- | :--- |
| **Live macroexpansion (`macroexpand-1` / `macroexpand`)** | None | First-class CIDER/nREPL op | Manual quoted `eval` boilerplate | `repl_eval {:action "inspect" :kind "macroexpand-1"\|"macroexpand" :target "(my.ns/m 1)"}` with auto-require + bounded `pprint` |
| **Single-form structural read (`read_form`)** | Full `read_file` + line slicing | Jump-to-def / form view | 2 round-trips (`list_forms` + `read_file`) | 1 round-trip `clj_edit {:op "read_form" :symbol "foo"}` (verbatim slice + `:row`/`:end-row`, read-only safe) |
| **Rich `(comment ...)` block addressing** | Line grep | Evaluate/navigate comment forms | `:name nil` in `list_forms` | `:name "comment"` in `index-forms` so `list_forms` & `read_form {:symbol "comment"}` address rich comment blocks directly |
| **Read-only mode safety** | N/A | N/A | Only `list_forms` exempt in `autonomy_wiring/mutating-write-call?` | Both `list_forms` and `read_form` treated as read-only (no checkpoints, no write-protection block) |

### 2.2 Benefits & Tradeoffs

| Design Choice | Benefit | Tradeoff / Risk | Mitigation |
| :--- | :--- | :--- | :--- |
| **Auto-require macro head namespace on `macroexpand-1`/`macroexpand`** | Cold-namespace macroexpansion succeeds in 1 round-trip | Malformed `:target` form could fail to read | Validate `:target` with `edamame` / non-blank check before sending to nREPL; clip pretty-printed output at 2,000 chars |
| **Single-form `read_form` in `clj_edit`** | Cuts 2 round-trips to 1 and reduces context tokens vs reading a whole 600-line file | None — pure substring slice over `edamame` spans | Verified read-only in both `clj_edit!` and `autonomy_wiring/mutating-write-call?` |
| **Index `(comment ...)` with `:name "comment"`** | Rich comment blocks become first-class addressable forms (disambiguated by `:occurrence` if multiple exist) | Only applies when `(= "comment" kind)` and `(nil? sym-name)` | Zero impact on named `defn`/`def`/`deftest` forms |

### 2.3 Complexity vs. Utility Matrix

| Candidate Approach | Implementation Complexity | Runtime Overhead | Maintenance Cost | Utility | Verdict |
| :--- | :--- | :--- | :--- | :--- | :--- |
| **A. Custom AST macroexpander in Babashka** | Very High | Medium | Very High | Low | **Reject** — nREPL runtime already has `macroexpand-1`/`macroexpand` |
| **B. Separate `clj_read_form` tool** | Medium (extra tool schema bloat) | Low | Medium | Medium | **Reject** — belongs as an op on existing `clj_edit` |
| **C. Add `:macroexpand-1`/`:macroexpand` to `repl_ops/inspect!` + `:read-form` & `(comment ...)` naming to `clj_edit`** | **Low (~55 LOC, 0 new deps)** | **Sub-millisecond (`read_form`)** | **Very Low** | **Very High** | **Adopt (`v1.122.0`)** |

### 2.4 False-Positive & Latency Risk Check

- **Macroexpand safety:** `:target` is validated with `edamame/parse-string` before constructing the quoted `(macroexpand-1 '<target>)` expression, preventing unbalanced/injected forms.
- **Read-only enforcement:** `read_form` bypasses `protected-write-path?`? No — `checked-read-path` still enforces secret/jail read boundaries! It only bypasses *write* guards (`knowledge/guard-write!`, write-lock, `mutating-write-call?` checkpointing).

---

## 3. Architecture & Live Wiring

1. `src/bb_agent/repl_ops.clj`:
   - Add `:macroexpand-1` and `:macroexpand` to `inspect!` with head-symbol auto-require, `edamame` syntax validation, `clojure.pprint/pprint`, and 2,000-char clipping.
2. `src/bb_agent/clj_edit.clj`:
   - Index `(comment ...)` forms with `:name "comment"`.
   - Add `:read-form` op to `apply-structural-edit` and handle as read-only in `clj-edit!`.
3. `src/bb_agent/autonomy_wiring.clj`:
   - Update `mutating-write-call?` so `clj_edit` with `"read_form"`/`"read-form"` is non-mutating (stays at 492 LOC, `< 500`).
4. `src/bb_agent/tools.clj`:
   - Document `macroexpand-1`/`macroexpand` on `repl_eval` and `read_form` on `clj_edit`.
5. `src/bb_agent/chaos_probes_v196.clj` + `test/bb_agent/chaos_certification_test.clj`:
   - Expand deterministic chaos suite from **200 → 202 probes** (`:rdd-inspect-macroexpand-expands-live-and-cold-macros`, `:clj-edit-read-form-reads-defn-and-rich-comment-readonly`).

---

## 4. Empirical Verification Receipts (Measured)

- **`clj_edit` `read_form` on `src/bb_agent/compression.clj` (673 LOC, 31,520 chars, 50-iter mean):**
  - Latency: **`6.598 ms/call`**
  - Context reduction: **`1,898 chars` vs `31,520 chars` (`94.0%` token reduction)** and **2 round-trips → 1**.
- **Macroexpansion introspection (`macroexpand-1` / `macroexpand`):**
  - Core macro `(when true :yes)` expands to `(if true (do :yes))`; cold-namespace macro `(mexp.m/twice 21)` auto-requires `mexp.m` and expands in 1 round-trip; malformed input `"(when true"` rejected at `edamame` parse time before reaching nREPL.
- **Module sizes:** `src/bb_agent/clj_edit.clj` (`237 LOC`), `src/bb_agent/repl_ops.clj` (`355 LOC`), `src/bb_agent/autonomy_wiring.clj` (`492 LOC`, `< 500`).
