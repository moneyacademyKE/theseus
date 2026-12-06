# ADR 0090 — Atomic Multi-Edit (`edit_file :edits`), `search` Context Lines & Case-Insensitive Matching (`v1.74.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Pillar:** Pillar B — Core Coding-Agent Effectiveness & Friction Removal (following Pillar A in `v1.73.0`)
- **Benchmark Bar:** OpenCrabs (plus Claude Code / OpenCode / Codex ergonomics; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Rich Hickey Gap Analysis

### Problem Statement

In long-horizon coding sessions, two recurring tool-ergonomics friction points cost extra LLM turns, extra tool calls, and avoidable mid-refactor failure states:

1. **No atomic multi-edit in `edit_file` (`bb-agent.tool.file`):**
   - Modifying `N` separate locations in one file (e.g., adding a `require`, adding a helper, and wiring it at a call site) forces `N` sequential `edit_file` tool calls, `N` atomic disk writes, and `N` `syntax-check-content` runs.
   - Worse, if edit `#2` fails (e.g., ambiguous match or typo), edit `#1` is already committed to disk — leaving the file half-refactored. And in Clojure/JSON/EDN, splitting or balancing delimiters across two edits in one file fails intermediate syntax checks if applied one call at a time.
   - Bonus cleanup: both `write-file!` and `edit-file!` still called `syntax-check-content` twice on invalid syntax (once in the `cond` predicate, once in the error branch).

2. **No surrounding context lines or case-insensitive mode in `search` (`bb-agent.tool.file`):**
   - `search` returns only the matching line (`:line/number`, `:line/text`), forcing an extra `read_file` turn almost every time the agent needs 2–3 lines around a match (such as a function header or map key).
   - Case-insensitive literal search currently forces the model to opt into regex mode with `(?i)` and remember to escape regex metacharacters (`[`, `(`, `.`, `?`, `+`).

### Feature Comparison Table

| Capability | Theseus (`v1.73.0`) | OpenCrabs / Claude Code / OpenCode / Codex | Gap & Real-World Impact |
|---|---|---|---|
| **Single-file atomic multi-edit (`:edits`)** | Absent — 1 edit per `edit_file` call; partial failure leaves disk half-edited | Supported (`MultiEdit` / `Edits` array) — all-or-nothing in-memory apply, 1 syntax check, 1 disk write | High: cuts multi-hunk refactors from `N` turns to `1` turn and eliminates half-applied files |
| **Per-edit failure pinpointing (`:edit-index`)** | N/A | Reports failing edit index + match diagnostics | High: agent fixes the exact failing hunk without re-reading or re-guessing |
| **`search` surrounding `:context_lines`** | Absent — match line only | Supported (`-C` / `context_lines`, bounded) | High: eliminates follow-up `read_file` calls for inspecting call sites & signatures |
| **`search` `:case_insensitive` flag** | Absent — requires regex `(?i)` + manual escaping | Supported natively for both literal and regex queries | Medium-High: eliminates regex-escaping mistakes on literal symbols |
| **Single-eval `syntax-check-content`** | Called twice on invalid syntax in `write-file!` & `edit-file!` | Single evaluation | Low-Medium: removes wasted parse on error paths |

### Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **`edit_file` `:edits` vector** | 1 turn + 1 disk write + 1 syntax check for multi-hunk edits; all-or-nothing atomicity; preserves BOM/CRLF normalization and no-op detection; `:edit-index` pinpoints failures | Sequential application means later edits see earlier edits' text (explicitly documented in schema). Reject empty `:edits []` and non-map elements cleanly; cap nothing artificial beyond `max-write-bytes`. |
| **`search` `:context_lines` (0..10)** | Gives surrounding lines inline (`:context/before`, `:context/after`) without an extra `read_file` round trip | Could bloat output if unbounded → clamp to `0..10`, clip each context line via `max-search-line-chars`, and **omit** `:context/before` / `:context/after` when `context_lines` is `0` (zero overhead on default searches). |
| **`search` `:case_insensitive`** | Works cleanly for both literal strings (no regex escaping) and regexes (`Pattern/CASE_INSENSITIVE`) | Whole-file fast-path lowercases `raw` only when `case_insensitive` is truthy (`0 ms` impact on default case-sensitive searches). |
| **Single-eval `syntax-check-content`** | Removes duplicate `edamame`/JSON/EDN parse on invalid writes/edits | Zero behavioral change; strictly cleaner `let` binding. |

### Complexity vs. Utility Matrix

| Candidate | Implementation Complexity | Coding-Agent Utility | Latency / False-Positive Risk | Decision |
|---|---|---|---|---|
| `edit_file` atomic `:edits` batch | Low (~35 LOC pure reduce over `apply-edit-transform`) | **Very High** (cuts turns & eliminates partial-edit corruption) | **Zero** (default single-edit path unchanged; 1 write instead of `N`) | **Ship in `v1.74.0`** |
| `search` `:context_lines` (clamped `0..10`) | Low (~25 LOC in `search-file`) | **High** (eliminates follow-up `read_file` turns) | **Zero** (omitted when `0`; clipped lines) | **Ship in `v1.74.0`** |
| `search` `:case_insensitive` | Low (~15 LOC in `search!` / `search-file`) | **High** (literal case-insensitive search without regex escaping) | **Zero** (default case-sensitive path untouched) | **Ship in `v1.74.0`** |
| `write-file!` / `edit-file!` syntax-check dedup | Trivial (~8 LOC) | Medium (cleaner error path) | **Zero** | **Ship in `v1.74.0`** |

---

## 2. Decision & Architectural Design

1. **`bb-agent.tool.file/apply-edits-transform`** (pure):
   - When `:edits` is present in `edit_file` args:
     - Validate `(and (sequential? edits) (seq edits) (every? map? edits))`.
     - Fold over `(map-indexed vector edits)` starting from `stripped`, normalizing `\r\n` → `\n` on each edit's `:old_text`/`:new_text` when `crlf?` is true, and calling `apply-edit-transform`.
     - Short-circuit via `reduced` on the first `{:error ...}`, attaching `:edit-index idx` and prefixing the error with `"Edit #<idx+1> failed: ..."`.
     - On success, return `{:ok true :content final-content :mode :multi-edit :replacements total-replacements :edits-applied (count edits)}`.
   - `edit-file!` then runs its existing no-op check (`(= stripped (:content tx))`), size check, **single** `syntax-check-content`, knowledge protection guard, and **single** `aio/write-atomic-file!`.
2. **`bb-agent.tool.file/search!`**:
   - Accept optional `:context_lines` (integer `0..10`, parsed via `parse-opt-long`, clamped to `[0, 10]`, invalid non-integer returns explicit error) and `:case_insensitive` (boolean).
   - When `context_lines > 0`, attach `:context/before` and `:context/after` vectors of `{:line/number n :line/text clipped}` around each match.
   - When `case_insensitive` is true:
     - Regex mode compiles `(java.util.regex.Pattern/compile query java.util.regex.Pattern/CASE_INSENSITIVE)`.
     - Literal mode uses lowercased whole-file `str/includes?` fast-path and lowercased line matching.
3. **`bb-agent.tools/definitions`**:
   - Update `edit_file` schema with optional `"edits"` array property and relax `:required` from `["path" "new_text"]` to `["path"]` (since `:edits` supplies per-item `new_text`).
   - Update `search` schema with optional `"context_lines"` (`integer`, `0..10`) and `"case_insensitive"` (`boolean`).

---

## 3. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v174_multi_edit_and_search_context_test.clj`):**
  1. Atomic multi-edit applies 3 disjoint edits in one call (`:mode :multi-edit`, `:edits-applied 3`, `:replacements 3`, 1 disk write).
  2. Atomic rollback: when edit `#2` fails (not found / ambiguous) or combined result fails Clojure syntax check, **zero** edits are written to disk and error reports `:edit-index`.
  3. Multi-edit preserves CRLF/BOM, rejects empty `:edits []`, and rejects net no-op batches (`:no-op? true`).
  4. `search` with `:context_lines 2` returns clipped `:context/before` and `:context/after` with accurate 1-based `:line/number`, clamped at file boundaries and omitted when `context_lines` is `0`/omitted.
  5. `search` with `:case_insensitive true` matches both literal (including regex metacharacters like `[Foo]`) and regex queries case-insensitively while default remains case-sensitive.
  6. Advertised schemas in `bb-agent.tools/definitions` expose `edits` on `edit_file` and `context_lines` + `case_insensitive` on `search`.
- **Chaos probes (`bb-agent.chaos-probes-hardening`, 114 → 116 probes):**
  - `:edit-file-multi-edit-atomic-rollback-on-failure`
  - `:search-context-lines-and-case-insensitive-bounded`
