# ADR 0266: Restore Live Mid-Turn Narration in Telegram Flow Cards (`v2.64.0`)

- **Date:** 2026-12-26
- **Status:** Accepted & Verified (`v2.64.0`)

## Context

Under `:tools/mode :codemode` with reasoning models (`opencrabs/combo`, `oai/gpt-6.3-astra`), tool-calling rounds frequently emit empty `:content` while streaming only `:reasoning_content` and `tool_calls`. Because `provider.clj` did not stream `:reasoning_content` deltas and `codemode-prompt-block` did not invite a brief mid-turn narration sentence, the Flow Card showed only the folded tool list with no live mid-turn narration.

## Decision

1. **Stream `:reasoning/delta` (`provider.clj`, `core.clj`, `telegram_flow.clj`):** Add optional `:stream/on-reasoning` callback on streaming OpenAI-compatible requests and render a bounded `💭 <i>…</i>` live thought tail in `telegram_flow_render.clj` whenever assistant `:stream-preview` is blank.
2. **Workflow `:description` Fallback (`telegram_flow.clj`, `telegram_flow_render.clj`):** Capture `run_workflow` `:description` on `:tool/call` so even silent rounds display `💬 <i><description></i>` until real assistant text arrives.
3. **Mid-Turn Narration Prompt (`workflow_helpers.clj`):** Add a 1-line instruction in `codemode-prompt-block` asking the model to write 1 crisp narration sentence before each tool/workflow round (real `:text/delta` always supersedes `💭` / workflow fallback).

## Consequences

- Every active turn now displays live mid-turn narration in the Telegram Flow Card regardless of whether the model emits prose, reasoning tokens, or silent workflow calls.
- All modified files remain `<500 LOC` with zero new dependencies.
