# ADR 0089 — `search` Directory Subtree Pruning, `protected-secret-path?` Syscall Caching & Gate/Syntax-Check Deduplication (`v1.73.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.73.0` (114-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & Empirical Measurements

Profiling Theseus's hot paths after `v1.72.0` revealed a severe latency bottleneck in `tool/search` and redundant computation in `tool/path.clj`, `tool/file.clj`, and `autonomy_wiring.clj`:

1. **`tool/search` took `455 ms/op` on this repository:**
   - `glob-files` called `(fs/glob base "**")`, which recursively descended into `.git/` (thousands of `.git/objects/xx/*` files), `node_modules/`, `target/`, `.cpcache/`, and `.clj-kondo/` BEFORE filtering them out post-hoc in `searchable-file?`.
   - `searchable-file?` called `path/protected-secret-path?` on every walked file — and `protected-secret-path?` ran **19 `fs/canonicalize` syscalls per call** (`0.221 ms/op`) recomputing the same 18 static protected paths (`theseus-protected-paths`, `user-home-secret-paths`, `~/.gnupg`, `~/.ssh`) over and over!
   - `search-file` ran `str/split-lines` on every searched file even when a literal search `(str/includes? content query)` was false.
2. **Duplicate Evaluations on Hot Guards:**
   - `autonomy_wiring/pre-tool-gate` evaluated `tool-breaker/allow?`, `shell-lexer/catastrophic-command?`, and `security/check-url-ssrf` **twice** on every blocked call (once in the `cond` predicate, once in the branch body).
   - `tool/file.clj` (`write-file!` & `edit-file!`) evaluated `syntax-check-content` **twice** whenever a file had invalid Clojure/JSON/EDN syntax.

---

## 2. Rich Hickey Gap Analysis

| Seam | Before (`v1.72.0`) | After (`v1.73.0`) | Expected Impact |
|---|---|---|---|
| `tool/file.clj` `glob-files` | `(fs/glob base "**")` walks `.git/` & vendor dirs, filters after | `fs/walk-file-tree` with `:skip-subtree` at `pre-visit-dir` for `.git` & `default-ignored-search-dirs` + `java.nio.file.FileSystems/getPathMatcher` for `:glob` | Eliminates thousands of wasted dir/file visits |
| `tool/path.clj` `protected-secret-path?` | 19 `fs/canonicalize` syscalls per call (`0.221 ms/op`) | Keyed memo cache on `[home user-home]` (1 syscall per call, respects `with-redefs [config/home ...]`) | **~10× faster** `protected-secret-path?` |
| `tool/file.clj` `search-file` | Splits every file into lines before checking literal `query` | Fast-path `(str/includes? content query)` before `str/split-lines` for literal queries | Eliminates line-array allocations on non-matching files |
| `autonomy_wiring.clj` & `tool/file.clj` | Duplicate `allow?`, `catastrophic-command?`, `check-url-ssrf`, and `syntax-check-content` calls | Single evaluation bound in `let` | Zero redundant parses/checks |

---

## 3. Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `fs/walk-file-tree` subtree pruning + literal fast-path in `search` | Low (~35 LOC) | Very High (10×+ faster `search` tool) | Very Low | **IMPLEMENT** |
| 2. `[home user-home]` memoized protected-path set in `tool/path.clj` | Low (~15 LOC) | High (19 → 1 syscall per path check) | Very Low | **IMPLEMENT** |
| 3. Single-pass guard/syntax-check binding in `autonomy_wiring` & `tool/file` | Trivial (~15 LOC) | Medium (cleaner, faster fail paths) | Very Low | **IMPLEMENT** |

---

## 4. Decision & Architecture

1. **`src/bb_agent/tool/path.clj`:** Cache `{:exact-set :gnupg :ssh-dir}` per `[home-str user-home]` in a bounded atom (`protected-roots-cache`, reset cleanly if size > 64) so `protected-secret-path?` does 1 `safe-canonical` instead of 19 while remaining 100% isolated under `with-redefs [config/home ...]`.
2. **`src/bb_agent/tool/file.clj`:**
   - Replace `(fs/glob base "**")` in `glob-files` with `fs/walk-file-tree` using `:pre-visit-dir` returning `:skip-subtree` for `.git` and `default-ignored-search-dirs` (when the dir is not `base` itself, preserving explicit searches inside ignored dirs). Apply `FileSystems/getDefault().getPathMatcher("glob:...")` when `:glob` is provided.
   - Fast-path literal `search-file` with `(when (or compiled-re (str/includes? content query)) ...)` before `str/split-lines`.
   - Bind `syntax-check-content` once in `write-file!` and `edit-file!`.
3. **`src/bb_agent/autonomy_wiring.clj`:** Bind `tool-breaker/allow?`, `shell-lexer/catastrophic-command?`, and `security/check-url-ssrf` once in `pre-tool-gate`.
4. **114-Probe Chaos Suite:** Add `:search-prunes-git-and-vendor-subtrees-without-descending` and `:protected-secret-path-cache-isolates-rebound-config-home` → **114 probes**.
