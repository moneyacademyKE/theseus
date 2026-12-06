# ADR 0075 — Shell/Browser-CLI Timeout Partial-Output Preservation (`exit 124`), `browser_cli` Process-Tree Isolation & Actionable `edit_file` Match Diagnostics (`v1.59.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.59.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent process-lifecycle & edit-recovery patterns (Claude Code, Codex CLI, OpenCode, Aider, Cline, Roo Code)

## Context

Three concrete runtime-friction bugs were uncovered by inspecting `src/bb_agent/tool/process.clj` and `src/bb_agent/tool/file.clj` against 2026 harness process-lifecycle and edit-recovery standards:

1. **`browser_cli` Ignored `:timeout`, Leaked Daemon Secrets & Left Stdin Open (`src/bb_agent/tool/process.clj`):**
   `browser-cli!` passed `:timeout` to `babashka.process/process` — which silently ignores `:timeout` (only `p/shell` honors it) — and blocked indefinitely on `@(p/process ...)` without `deref` timeout, `p/destroy-tree`, `:in ""`, or `sanitized-shell-env`. A hung browser CLI could freeze an entire agent turn forever while inheriting daemon API keys (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `TELEGRAM_BOT_TOKEN`, `THESEUS_WEB_PASSWORD`).

2. **`run-shell!` Timeout Discarded Partial Output & Skipped `aci/diagnose-exit` (`src/bb_agent/tool/process.clj`):**
   When `run-shell!` timed out, it called `(p/destroy-tree process)` and returned `{:stdout "" :stderr "" :exit/code nil :timed-out? true}`. That threw away all partial stdout/stderr emitted before the hang (blinding the agent to *which* test or step stalled) AND left `:exit/code nil`, causing `autonomy_wiring/post-tool-pipeline` (`(integer? (:exit/code result))`) to skip `aci/diagnose-exit` — even though `aci/diagnose-exit` already has an explicit `#{124 143}` timeout-hint branch!

3. **Blind `edit_file` Match Failures (`src/bb_agent/tool/file.clj`):**
   - On ambiguous `old_text` matches (both exact and fuzzy-line), `edit_file` reported the count (`matched N times`) without listing the 1-based line numbers (`:match-lines`), forcing the agent to burn an extra `search`/`read_file` turn to locate the duplicates.
   - On `old_text not found`, `edit_file` returned a bare string with no nearest-line hint, causing weaker/router models to retry the same drifted snippet in a loop.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Claude Code / Codex / OpenCode (2026) | Theseus `v1.58.0` | Theseus `v1.59.0` (Target) |
|---|---|---|---|---|
| Shell timeout partial stdout/stderr capture | Partial | Preserves partial output before SIGTERM/SIGKILL | Discards (`""`) | Bounded partial stdout/stderr via `StringWriter` (16 KB cap) |
| Shell timeout POSIX exit code (`124`) → `aci/diagnose-exit` | Exit code mapped | Explicit timeout exit code (`124`/`137`) | `:exit/code nil` (skips `diagnose-exit`) | `:exit/code 124` (wires straight into `aci/diagnose-exit`) |
| `browser_cli` hard timeout + tree teardown + env scrubbing | N/A | Isolated child env + hard deadline | Ignored `:timeout`, raw `(System/getenv)`, open stdin | `deref` timeout + `p/destroy-tree` + `:in ""` + `sanitized-shell-env` |
| `edit_file` ambiguous match line numbers (`:match-lines`) | Line-aware | Line numbers reported on ambiguity | Count only | 1-based `:match-lines` (up to 10) + `"on lines ..."` |
| `edit_file` not-found nearest-line recovery hint | Contextual error | Actionable suggestion / closest line | Terse `"not found"` | Token-overlap `:nearest-line` + trimmed snippet hint |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| `StringWriter` partial output + `:exit/code 124` on `run-shell!` & `browser-cli!` timeout | Low (~35 LOC shared `run-bounded-process!` helper) | Very High — eliminates infinite `browser_cli` hangs, secret leaks, and blind shell timeouts | 16 KB cap prevents OOM on runaway `yes` loops | **Ship** |
| `git-status!` `:in ""` + `sanitized-shell-env` hygiene | Trivial (~2 LOC) | Medium — closes last raw-env child spawn in `process.clj` | Zero risk | **Ship** |
| `edit_file` `:match-lines` on ambiguity + `:nearest-line` token-overlap hint on miss | Low (~45 LOC pure functions) | High — cuts multi-turn edit retry loops on router/coding models | Pure read-only diagnostic on error path; zero change to match semantics | **Ship** |
| Full Levenshtein fuzzy auto-rewrite on `edit_file` | Medium-High | Medium | Risk of silent wrong-site edits; existing unique trimmed-line fallback + hashline is safer | **Defer** |

## Decision

1. Extract a cohesive `run-bounded-process!` helper in `src/bb_agent/tool/process.clj` used by both `run-shell!` and `browser-cli!`:
   - Passes `:in ""`, `:env (sanitized-shell-env (System/getenv))`, and `java.io.StringWriter` sinks for `:out` and `:err`.
   - Awaits `(deref proc timeout ::timeout)`; on timeout calls `(p/destroy-tree proc)`, captures bounded partial `:stdout`/`:stderr` (capped at `16384` chars with `"\n[truncated partial output]"`), and returns `:exit/code 124` + `:timed-out? true`.
   - Also pass `:in ""` and `:env (sanitized-shell-env (System/getenv))` in `git-status!`.
2. Upgrade `apply-edit-transform` in `src/bb_agent/tool/file.clj`:
   - Compute 1-based `:match-lines` (capped at 10) on ambiguous exact & fuzzy-line matches and include `"on lines 12, 45, ..."` in `:error` (and pass `:match-lines` through in `edit-file!` error metadata).
   - Compute `:nearest-line` (best token-overlap line ≥ 0.4 against the first non-blank line of `old_text`) on not-found errors and include `"Closest match near line N: <snippet>"` in `:error` (and `:nearest-line` in error metadata).
3. Add Red/Green TDD tests in `test/bb_agent/v159_timeout_partial_output_and_edit_diagnostics_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **86 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- `autonomy_wiring/post-tool-pipeline` automatically attaches `:aci/exit-hint "Timeout/SIGTERM: scope the command or raise :timeout-ms."` on shell timeouts without any changes to `autonomy_wiring.clj`.
- Zero overlap with parallel-session WIP files.
