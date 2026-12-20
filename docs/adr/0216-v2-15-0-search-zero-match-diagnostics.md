# ADR 0216 — v2.15.0: `search` Zero-Match Recovery Diagnostics (Regex, `-`/`_` Identifier & `files_only` Parity)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness
- **Benchmark Bar:** OpenCrabs + diagnostic-rich coding-agent tool error recovery (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`src/bb_agent/tool/file_search.clj` (`search!`) previously returned a single zero-match hint (`:case-insensitive-files`) — and only when `files_only` was false. Three recurring agent search failures returned a silent empty `{:matches []}` or `{:files []}` with zero guidance:

1. **Regex-in-literal-mode:** Passing `query: "foo|bar"` or `"defn\\s+foo"` with `regex` unset yields 0 literal hits instead of telling the agent `regex=true` matches.
2. **Clojure `-` ↔ `_` mismatch:** Searching `"taste_loop"` in code (which uses `"taste-loop"`) or `"file-edit"` in paths/requires yields 0 hits with no hint.
3. **`files_only: true` blindness:** The existing case-insensitive fallback was explicitly skipped when `files_only` was true.

## 2. Rich Hickey Gap Analysis

| Zero-Match Failure Class | OpenCrabs `search` | Theseus `v2.14.0` | Theseus `v2.15.0` (`zero-match-hint`) |
|---|---|---|---|
| **Case mismatch (`matches` mode)** | Silent `[]` | `:case-insensitive-files` + `:hint` | `:case-insensitive-files` + `:hint` |
| **Case mismatch (`files_only: true`)** | Silent `[]` | Silent `[]` | `:case-insensitive-files` + `:hint` |
| **Regex metachars in literal mode (`foo\|bar`, `\s+`, `.*`)** | Silent `[]` | Silent `[]` | `:regex-files` + `:hint` (`retry with regex=true`) |
| **Clojure `-` ↔ `_` identifier mismatch** | Silent `[]` | Silent `[]` | `:alternate-identifier-files`, `:alternate-query` + `:hint` |
| **Happy-path overhead (`>= 1` match)** | 0 ms | 0 ms | **0 ms** (fallback runs strictly on 0-match offset=0) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Ordered `zero-match-hint` fallback (case → regex → `-`/`_` swap)** | 1 | 5 | Eliminates 1–3 wasted search turns on the 3 most common coding-agent search slips; reuses warm `search-text-cache` | Runs only on 0-match `offset=0` searches and short-circuits on the first hit (`take 3` files) |

## 4. False-Positive & Latency Risk Check

- **Zero happy-path cost:** Never invoked when `(:matches page)` or `(:files page)` is non-empty or `offset > 0`.
- **Regex safety:** Wraps `re-pattern` in `try/catch` so invalid regex-like literal strings (e.g. `"[unclosed"`) silently skip the regex probe instead of throwing.
- **No behavior mutation:** Still returns exact `0` matches in `:matches`/`:files` (never silently rewrites the query), attaching advisory `:hint` + structured file list.

## 5. Recommendation

Add `zero-match-hint` to `src/bb_agent/tool/file_search.clj`, wire it into `search!` for both `matches` and `files_only` modes, add unit tests in `test/bb_agent/tool_file_test.clj`, and add deterministic chaos probe `:search-zero-match-diagnostics-detect-regex-identifier-and-case-misses` (`250/250`).
