# ADR 0292 — File-Edit Safety, 60s `verify_cmd` Parity, Delimiter Warnings & Stale Lock Hygiene (`v2.90.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.90.0`

## Context

`file_edit.clj` had drifted from `file_io.clj` on four points, and the lock directory had no hygiene at all:

1. **Three missed `verify_cmd` timeouts.** The `run-verify-cmd!` calls in `edit-files-batch!`, the write branch, and the edit branch still passed a hardcoded `30000` ms, while `file_io.clj` had already moved to `60s` in `v2.88.0`.
2. **Batch failures lost their position.** When a `:files` batch item failed without a `:path`, the error named the missing path rather than the batch index and the keys actually received.
3. **`old_text` misses were dead ends.** An `old_text not found` error that could name a nearest line still left the model with nothing to act on except resending the same `old_text`.
4. **Delimiter damage passed silently.** An edit that unbalanced a `.blood`, `.rs`, `.go`, `.js`, `.ts`, `.tsx`, `.jsx`, `.java`, `.c`, `.h`, `.cpp`, `.hpp`, `.css`, or `.json` file was applied with no comment- or string-awareness.
5. **Stale `.cli-thread-*.lock` files accumulated.** Nothing pruned lock files left behind by dead sessions.

## Decision

1. Replace the three missed hardcoded `30000` ms `run-verify-cmd!` calls in `src/bb_agent/tool/file_edit.clj` with a single `default-verify-cmd-timeout-ms` (`60000`), matching `file_io.clj` from `v2.88.0`.
2. Give batch failures their position: when a `:files` batch item fails without `:path`, the error output names the batch index and the keys received (e.g. `Batch edit failed on item #0 (keys: [:old_text]): …`), and the result carries `:failed-index`.
3. Make `old_text` recovery actionable: an `old_text not found` error with a nearest line now instructs the model not to resend the same `old_text`, and points at the exact line range to re-read or replace via `start_line`/`end_line`.
4. Add comment/string-aware `delimiter-balance` + `delimiter-transition-warning` in `src/bb_agent/tool/file_edit.clj`, covering `.blood`, `.rs`, `.go`, `.js`, `.ts`, `.tsx`, `.jsx`, `.java`, `.c`, `.h`, `.cpp`, `.hpp`, `.css`, `.json`. `:warnings` is attached only when an edit transitions a file from balanced to unbalanced — it never blocks the edit.
5. Add `prune-stale-session-locks!` and `prune-stale-home-session-locks!` in `src/bb_agent/state_hygiene.clj` (built by a `theseus v2.89.0` swarm worker), each guarded by 5 checks: name pattern, regular non-symlink file, `0`-byte, mtime older than the TTL, and a re-check under the OS lock immediately before unlink.

## Verification

- `bb-agent.file-edit-swarm-fixes-test` + `bb-agent.state-hygiene-lock-test` → `17` tests, `66` assertions, `0` failures, `0` errors.
- `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).
