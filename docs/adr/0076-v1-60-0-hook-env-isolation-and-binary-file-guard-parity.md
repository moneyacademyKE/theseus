# ADR 0076 — Lifecycle Hook Secret-Env Isolation & Shared Binary-File Guard Parity Across `read_file`, `edit_file`, `document_read` and `search` (`v1.60.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.60.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding-agent harness security & context-hygiene standards (Claude Code, Codex CLI, OpenCode, Goose)

## Context

Direct inspection of `src/bb_agent/hooks.clj`, `src/bb_agent/tool/file.clj`, and `src/bb_agent/tool/process.clj` surfaced two asymmetric safety & token-hygiene gaps:

1. **Lifecycle Hook Subprocess Secret-Env Leakage (`src/bb_agent/hooks.clj`):**
   While `shell`, `browser_cli`, and `git_status` strip daemon secret env vars (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `TELEGRAM_BOT_TOKEN`, `THESEUS_WEB_PASSWORD`, `AWS_SECRET_ACCESS_KEY`, `*_SECRET`, `*_API_KEY`, `*_BOT_TOKEN`, `*_PASSWORD`) and inject non-interactive guards (`CI=true`, `GIT_TERMINAL_PROMPT=0`, `PAGER=cat`, `GIT_PAGER=cat`) via `bb-agent.tool.process/sanitized-shell-env`, `bb-agent.hooks/eval-hook-process` spawned hook commands with the raw parent daemon environment. Any project-level `.theseus/hooks.edn` command could read daemon API keys directly from its process environment.

2. **Asymmetric Binary-File Guard & Misleading Recovery Hint (`src/bb_agent/tool/file.clj`, `src/bb_agent/tool/process.clj`):**
   - `read_file` and `search` checked a private `binary-file?` (NUL-byte probe on the first 512 bytes), and `read_file` returned `"Refused: binary file (use document_read or shell): <path>"`.
   - Yet `document_read` in `bb-agent.tool.process` had **no** binary-file guard at all — following `read_file`'s own hint on a `.png`, `.sqlite`, `.wasm`, or compiled binary caused `document_read` to `slurp` raw binary bytes into a 20,000-character mojibake JSON string and burn context tokens.
   - `edit_file` in `bb-agent.tool.file` also lacked a `binary-file?` guard, allowing string-replace attempts on binary files.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Claude Code / Codex / OpenCode (2026) | Theseus `v1.59.0` | Theseus `v1.60.0` (Target) |
|---|---|---|---|---|
| Hook child-process secret-env scrubbing | Scoped env | Scrubbed/isolated hook env | Raw daemon `(System/getenv)` | `tproc/sanitized-shell-env` + non-interactive guards |
| Binary/NUL-byte guard on `read_file` & `search` | Present | Present (metadata summary) | Present (`private` in `tool.file`) | Shared `tool.path/binary-file?` |
| Binary/NUL-byte guard on `edit_file` | Present | Present | Missing | Refuses with `:binary? true` + `:executed? false` |
| Binary/NUL-byte guard on `document_read` | Present | Present | Missing (contradicted `read_file` hint) | Refuses with `:binary? true` + `:executed? false`; `read_file` hint fixed |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Wire `tproc/sanitized-shell-env` into `hooks/eval-hook-process` | Trivial (~2 LOC) | High — closes daemon secret exfiltration via project `.theseus/hooks.edn` | Hooks needing custom non-secret vars still inherit `PATH`, `HOME`, `LANG`, `TMPDIR`, `GIT_*` | **Ship** |
| Promote `binary-file?` to `bb-agent.tool.path/binary-file?` and enforce across `read_file`, `edit_file`, `document_read`, `search` | Very Low (~15 LOC net, removes duplicate private helper) | High — eliminates binary mojibake token burn and fixes contradictory `read_file` hint | Pure 512-byte NUL probe; text/UTF-8 files unaffected | **Ship** |
| MIME-magic / full binary parser inside `document_read` | High (new deps or complex parsers) | Low | Violates Rule 19 (zero new deps); `shell` (`file`, `strings`, `hexdump`) already covers binary inspection | **Defer** |

## Decision

1. Update `bb-agent.hooks/eval-hook-process` to pass `:env (tproc/sanitized-shell-env (System/getenv))` so every lifecycle hook runs with daemon secrets stripped and non-interactive env guards active.
2. Promote `binary-file?` to `bb-agent.tool.path/binary-file?` (single source of truth) and enforce it in:
   - `read_file` (with `:binary? true` and accurate recovery hint `"Refused: binary file (use shell tools like file/strings/hexdump): <path>"`),
   - `edit_file` (with `:binary? true` and `:executed? false`),
   - `document_read` (with `:binary? true` and `:executed? false`),
   - `search` (`searchable-file?`).
3. Add Red/Green TDD tests in `test/bb_agent/v160_hook_env_and_binary_guard_parity_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **88 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Every child-process spawner in the tool & hook execution path (`shell`, `browser_cli`, `git_status`, `hooks`) now uniformly strips daemon secrets.
- Every text-oriented file tool (`read_file`, `edit_file`, `document_read`, `search`) now shares a single deterministic binary-file guard.
