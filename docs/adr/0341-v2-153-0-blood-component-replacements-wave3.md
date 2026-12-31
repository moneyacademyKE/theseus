# ADR 0341 — Native Blood Wave 3 Component Replacements: `blood-file-list`, `blood-brain-search` & `blood-session-scan` (`v2.153.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.153.0`)
- **Context:** Three compiled native Blood kernels already installed in `/Users/moe/.local/bin/` (`blood-file-list`, `blood-brain-search`, `blood-session-scan`) had not yet replaced the pure-Clojure hot paths in `repo_map.clj`, `brain.clj`, and `stats.clj`.

## Decision

Wire all three native Blood kernels into their Clojure production counterparts via a 3-worker disjoint swarm (keeping graceful pure-Babashka fallbacks for CI portability where `~/.local/bin/blood-*` is absent):

1. **`blood-file-list v0.2.0` → `src/bb_agent/repo_map.clj` (`src/bb_agent/blood_file_list.clj`):**
   - Upgraded `/Users/moe/blood-file-list/main.blood` to use `std.sys.FileKind` and support `--ignore`, `--ext`, `--max`, and `--no-follow-dir-symlinks`, achieving **`13.35×` speedup** on pruned repo walks (`7.47 ms` vs `99.75 ms`).
   - Wired `blood-file-list/list-files!` into `repo_map/collect-repo-files` with exact output parity.
2. **`blood-brain-search` → `src/bb_agent/brain.clj`:**
   - Wired `blood-brain-search/search!` into `brain/recall-lessons`, preserving `quarantined-page?` / `revoked-by:` exclusions, `:review-only` budgets, and Clojure fallback.
3. **`blood-session-scan` → `src/bb_agent/stats.clj`:**
   - Added `forensic-summary` and `print-forensic-summary!` (included in `print-all!`) to scan `state/sessions` via native Blood without loading megabytes of EDN into SCI.

## Verification

- Combined 4 suites (`blood-file-list-test`, `blood-brain-wiring-test`, `blood-session-scan-wiring-test`, `test-support-live-test`): `0 failures, 0 errors`.
- `bb lint`: `errors: 0, warnings: 0`.
- `bb test-roster`: `430/430` (`never-run: 0`, `ghost: 0`, `run-but-not-required: 0`).
- `bb certify` (`v2.153.0`): **`100/100 (Grade A+)`**.
