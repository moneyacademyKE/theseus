# ADR 0065 — SHA-256 External Modification & Stale-Read Guard on `write_file` (`v1.49.0`)

- **Status:** Accepted
- **Date:** 2026-12-05
- **Release:** `v1.49.0`
- **Benchmark Bar:** OpenCrabs (Rule 20; excludes `AlcaponeCoder` and `hermes-beam`), cross-checked against 2026 coding-agent harnesses (Claude Code, OpenCode, Codex CLI).

---

## 1. Context & Problem Statement

In multi-actor workspaces (human IDE edits, background formatters, git checkouts, or parallel sub-agents), a boolean `read-before-edit` flag is necessary but insufficient:

- Inspecting `src/bb_agent/tool/file.clj:63-83` reveals `fully-read-paths` is an `(atom #{})` boolean set of `[session-id canonical-path]` with **no content snapshot**.
- Once an agent reads `foo.clj`, if a human or parallel agent modifies `foo.clj` on disk before the agent calls `write_file`, `(was-fully-read? sid target)` still returns `true` and `write_file` **silently clobbers the external edit**.
- Meanwhile, pure `mtime`-based guards (as documented in Claude Code IDE-autosave friction reports) suffer from false positives when an editor touches a file's timestamp without changing any bytes.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Comparison Matrix

| Capability | OpenCrabs (Bar) | 2026 Harnesses (Claude Code / OpenCode / Codex CLI) | Theseus `v1.48.0` | Theseus `v1.49.0` |
|---|---|---|---|---|
| Read-before-overwrite guard | `read_state.rs` (boolean set) | Tool-level read tracking | `fully-read-paths` boolean set | Preserved (`was-fully-read?`) |
| External modification detection | Not tracked | `mtime` check (Claude Code) or SHA-256 snapshot | **Blind** (silently clobbers external edits) | **SHA-256 content-hash snapshot** (`externally-modified?`, `:stale-read? true`) |
| IDE-autosave timestamp immunity | N/A | `mtime` triggers false positives on touch-without-change | N/A | **Immune** (hashes actual UTF-8 bytes, ignores identical-content `mtime` bumps) |
| Self-write / `edit_file` continuity | Tracks own writes | Refreshes snapshot on agent write | `edit_file` had no `:session/id` | **Refreshes SHA-256 on own `write_file` & `edit_file`** |

### 2.2 Benefits, Tradeoffs & Complexity vs. Utility

| Change | Complexity | Runtime Overhead | Safety / Autonomy Utility | Verdict |
|---|---|---|---|---|
| SHA-256 snapshot in `fully-read-paths` + `externally-modified?` check in `write_file` | Low (~35 LOC, stdlib `MessageDigest`) | <1ms per read/write | **Very High** (prevents silent clobbering of human/parallel-agent edits) | **Ship now** |
| Pass `:session/id` to `edit_file` and refresh snapshot after own writes/edits | Trivial (~8 LOC) | <1ms | **High** (zero false positives on `read -> edit -> write` sequences) | **Ship now** |
| Filesystem watcher daemon (`WatchService`) | High | Background thread overhead | Low incremental value over check-on-write | **Defer** |

---

## 3. Decision & Implementation Plan

1. **`src/bb_agent/tool/file.clj`:**
   - Replace `(atom #{})` with `(atom {})` mapping `[sid canonical-path]` → SHA-256 hex digest (using `java.security.MessageDigest`, zero new deps).
   - Add pure `content-sha256` and `externally-modified?`.
   - Refuse `write-file!` fail-closed with `:stale-read? true` when `(externally-modified? sid target)` is true.
   - Refresh `(mark-fully-read! sid target content)` after successful `write-file!` and `edit-file!` so consecutive agent writes succeed smoothly.
2. **`src/bb_agent/tool.clj`:**
   - Pass `:session/id` to `"edit_file"` alongside `"read_file"` and `"write_file"`.
3. **Red/Green TDD & Chaos (`test/bb_agent/v149_stale_read_guard_test.clj`, `src/bb_agent/chaos_probes_ops.clj`):**
   - Verify external modification blocks `write_file` with `:stale-read? true`, identical-byte `mtime` touch still succeeds, re-reading unlocks overwrite, and `read -> edit -> write` succeeds smoothly.
   - Expand deterministic chaos suite from 64 to **66 probes** and certify `100/100 Grade A+`.
