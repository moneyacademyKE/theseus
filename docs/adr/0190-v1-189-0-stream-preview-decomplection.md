# ADR 0190 — Decomplect Telegram Flow Stream Accumulation & Preview Windowing (`v1.189.0`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Live Friction Fix + Agent Effectiveness (Class-of-Defect Repair, `AGENTS.md` Rules 22–23)
- **Seam:** `src/bb_agent/telegram_flow.clj`

## Context & Observed Defect Shape

Live Telegram Flow Card observation (`localrouter` topic) and direct Babashka RDD replay exposed a single complection root cause in `bb-agent.telegram-flow`:

- **Accumulation** (appending raw SSE `:text/delta` tokens into `:stream-preview`) was complected with **presentation trimming** (`str/trim` inside `fit-preview-paragraphs`) and **blank-token filtering** (`(not (str/blank? delta))`).
- Meanwhile, `bb-agent.provider/accumulate-sse-chunk` (`src/bb_agent/provider.clj:283`) already emits whitespace-only deltas cleanly via `(not (empty? txt))`.

### Mechanical Defect Class (4 Sibling Failure Modes)

1. **Blank-token drop (`telegram_flow.clj:300`):** `(not (str/blank? delta))` drops whitespace-only deltas (`" "`, `"\n"`, `"\n\n"`), collapsing `"Hello" + " " + "world."` into `"Helloworld."`.
2. **Per-delta `str/trim` (`telegram_flow.clj:139,308`):** `fit-preview-paragraphs` runs `str/trim` on every incoming delta before storing `:stream-preview`, stripping trailing spaces/newlines from `"Live traffic. "` so the next token `"The"` glues onto the period (`"Live traffic.The"`).
3. **Missing round breaks on non-tool transitions (`telegram_flow.clj:321-369`):** `:stream-round-break?` was only set on `:tool/call`, omitting `:turn/self-heal`, `:fallback/switch`, `:infered/escalate`, `:codemode/auto-promoted`, and `:workflow/phase`. Mid-turn provider switches glued the new round's text straight onto the old sentence (`"First provider tried.Second provider resumed."`).
4. **Unbounded single mega-paragraph overflow (`telegram_flow.clj:146`):** `(or (empty? acc) (<= (+ used cost) cap))` keeps a single paragraph with no `\n\n` breaks verbatim even when it exceeds `preview-cap` (`2600` chars), pushing `render-flow` past Telegram's hard `4096`-character `editMessageText` limit (`8402` chars in baseline probe → `400 MESSAGE_TOO_LONG`).

## Rich Hickey Gap Analysis (Benchmark Bar: OpenCrabs)

### Feature Comparison Matrix

| Capability | OpenCrabs / OpenClaw Streaming | Theseus Before (`v1.188.0`) | Theseus After (`v1.189.0`) |
| --- | --- | --- | --- |
| Whitespace-only SSE deltas (`" "`, `"\n"`, `"\n\n"`) | Appended verbatim to raw stream buffer | Dropped by `(not (str/blank? delta))` | Appended verbatim (`pos? (count delta)`) |
| Trailing whitespace on live frontier | Preserved in accumulator; trimmed only at render | Stripped on every delta by `str/trim` | Preserved in accumulator; trimmed only in `render-flow` |
| Non-tool round boundaries (`fallback`, `self-heal`, `escalate`) | Structural break between agent rounds | Only `:tool/call` set `:stream-round-break?` | All 6 transition events set `:stream-round-break?` |
| Single mega-paragraph > `preview-cap` | Auto-split or bounded tail under 4096 | Unbounded (`8402` chars → `MESSAGE_TOO_LONG`) | Word-boundary tail window ≤ `preview-cap` (never mid-word) |
| Dependencies & I/O overhead | Gateway-managed buffer | Zero extra deps, 1200ms edit throttle | Zero extra deps, pure O(N) string windowing |

### Benefits & Tradeoffs

- **Benefits:**
  - Eliminates glued words/sentences (`Helloworld.`, `Live traffic.The`, `First provider tried.Second provider resumed.`) across every provider (OpenAI, Anthropic, OpenRouter, `:opencrabs`).
  - Eliminates silent `400 MESSAGE_TOO_LONG` Flow Card edit failures on long single-paragraph reasoning bursts without ever slicing mid-word.
  - Preserves exact `1200ms` Telegram edit throttle and async coalescing; zero new dependencies or network calls.
- **Tradeoffs:**
  - A single unbroken non-whitespace token longer than `2600` chars (e.g. a base64 blob) falls back to an exact `2600`-char tail slice rather than overflowing Telegram's `4096`-char hard limit.
  - Accumulator keeps up to `(* 2 preview-cap)` (`5200` chars) in memory per active turn, which is negligible (`~10 KB`).

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
| --- | --- | --- | --- |
| Patch only `:text/delta` `str/blank?` | Low | Low (leaves `str/trim`, round-break gaps, and 4096 overflow) | Reject — spot weld |
| Full Telegram `sendMessageDraft` migration | High (Bot API 9.x draft lifecycle + fallback matrix) | Medium (doesn't fix Flow Card blockquote/progress card) | Reject — YAGNI |
| **Decomplect pure accumulator (`append-stream-delta`) from render-time `fit-preview-paragraphs` + word-boundary tail + all 6 round breaks** | **Low (~35 LOC, pure functions)** | **High (fixes all 4 failure modes at the seam)** | **Recommended** |

### False-Positive & Latency Risk Check

- **False positives:** Pure string operations on Flow Card preview only; never touches final assistant replies (`assistant/final`), tool outputs, or session history.
- **Latency:** Sub-millisecond (`< 0.1ms`) in-memory string manipulation on the 1200ms-throttled Flow Card atom.

## Decision

Decomplect `:stream-preview` in `src/bb_agent/telegram_flow.clj` into:
1. `append-stream-delta`: pure accumulator that preserves all non-empty deltas (including whitespace-only tokens and trailing spaces), inserts `"\n\n"` cleanly on pending round breaks once non-blank text arrives, and bounds stored history without stripping trailing whitespace.
2. Unified round-break marking across `:tool/call`, `:turn/self-heal`, `:fallback/switch`, `:infered/escalate`, `:codemode/auto-promoted`, and `:workflow/phase`.
3. `fit-preview-paragraphs` (render-time only): preserves whole recent paragraphs up to `preview-cap` and windows any single over-budget paragraph on a clean whitespace boundary so `render-flow` stays under Telegram's `4096`-character limit.

## Empirical Receipts

- **Baseline (`v1.188.0`):**
  - P1 (`["Hello" " " "world." "\n\n" "Live traffic. " "The router works."]`): `"Helloworld.Live traffic.The router works."` (0/3 boundaries preserved)
  - P2 (`"First provider tried."` → `:fallback/switch` → `"Second provider resumed."`): `"First provider tried.Second provider resumed."` (0/1 round break)
  - P3 (600-word single paragraph, `8399` chars): `render-flow` length `8402` (`> 4096`, `MESSAGE_TOO_LONG`)
- **After (`v1.189.0`):** Recorded in `CHANGELOG.md` and pinned by `bb-agent.telegram-delight-test` + `bb chaos`.
