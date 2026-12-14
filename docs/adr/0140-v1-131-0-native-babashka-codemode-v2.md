# ADR 0140: Native Babashka Code Mode v2 — Auto-Generated `t/*` SCI SDK, Schema Compression & `/codemode` (`v1.131.0`)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Release:** `v1.131.0`
- **Gap Analysis:** [theseus-codemode-toolcalls-gap-analysis-2026-12-14.md](../audits/theseus-codemode-toolcalls-gap-analysis-2026-12-14.md)

## Context

Measured on `v1.130.0`, `tools/definitions` sends **32 tool schemas (27,527 chars / ~6,881 tokens)** on every single LLM round — ~137k tokens over a 20-round turn before any file is read. Meanwhile `src/bb_agent/workflow.clj` already embeds Babashka's zero-interop `sci.core` sandbox (`run_workflow`), but lacked:
1. A schema-projection mode (`:codemode` / `:hybrid`) to collapse the 32-tool schema payload.
2. An auto-generated, ergonomic `t/*` Clojure SDK inside the SCI sandbox (instead of stringly-typed `(call-tool "read_file" ...)`).
3. Fail-fast `(t/ok! ...)` / `(call-tool! ...)` unwrapping and in-sandbox `(t/list)` / `(t/search ...)` / `(t/help ...)` introspection.
4. A live `/codemode [on|hybrid|off|status]` toggle in Telegram/Web Deck.

## Decision

1. **Auto-Generated `t/*` SCI Tool SDK (`src/bb_agent/workflow.clj`):**
   - At `sci/init` time, dynamically project `tools/definitions` into the SCI namespace `t`:
     - Every tool `snake_case` name becomes `(t/<kebab-name> args)` (e.g., `(t/read-file {:path "bb.edn"})`, `(t/tg-userbot {:action "whoami"})`), routing strictly through `call-tool-fn` (so taint, secret firewall, approval gates, and `max-tool-calls` are 100% enforced).
     - `(t/list)` lists all available tool names & 1-line summaries.
     - `(t/search query)` filters tools by name/description.
     - `(t/help tool-name)` returns full description + parameter schema for any tool on demand.
     - `(t/ok! res)` and `(call-tool! name args)` unwrap `:output`/`:data`/`:result` on `:status :ok` and throw structured `ex-info` on `:error`/`:denied`.
2. **Code Mode Schema Projection (`src/bb_agent/tools.clj`, `src/bb_agent/core.clj`):**
   - Add `tools/for-mode [defs mode]` supporting:
     - `:classic` (default): all 32 tools (~6,881 tok)
     - `:hybrid`: 7 core tools (`read_file`, `edit_file`, `write_file`, `shell`, `plan`, `discover_tools`, `run_workflow`) (~75%+ schema reduction)
     - `:codemode`: 3 tools (`discover_tools`, `run_workflow`, `plan`) (~90%+ schema reduction)
   - Inject a compact Code Mode prompt block (`tools/codemode-prompt-block`) when `:codemode` or `:hybrid` is active so the LLM immediately uses `(t/...)`, `(parallel ...)`, and `(t/ok! ...)`.
3. **Live `/codemode` Command (`src/bb_agent/telegram_intake.clj`, `src/bb_agent/bot_commands.clj`):**
   - `/codemode [on|hybrid|off|status]` persists `:tools/mode` in `config.edn` and reports the live tool count & token savings immediately.

## Consequences

- Cuts per-turn tool schema overhead by **~78% (`:hybrid`) to ~91% (`:codemode`)** with zero new dependencies.
- Zero SDK drift: `t/*` is derived directly from `tools/definitions` data at runtime.
- `src/bb_agent/workflow.clj` stays `< 450 LOC` and passes `bb anti-slop` + `bb certify` (`100/100`).
