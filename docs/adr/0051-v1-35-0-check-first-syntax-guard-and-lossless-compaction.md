# ADR 0051 — `v1.35.0`: Check-First JSON/EDN Syntax Guard, Offload-Preserving Compaction Breadcrumbs & FRED+CNBC Macro Stress Migration

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.35.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source coding harnesses (OpenCode, Pi, mini-SWE-agent, OpenHands, Aider) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Research Findings

Fresh 2026 harness research highlighted two high-leverage reliability seams that separate production-grade autonomous coding loops from brittle single-shot agents:

1. **Check-First Pre-Write Verification (OpenCode / OpenHands / Aider):** Rather than letting an agent write broken configuration/data files (`bb.edn`, `package.json`, `.json`, `.edn`) to disk and discovering the syntax error two turns later, the harness validates structured formats *before* atomic write and returns the exact parser error with `:executed? false`. Theseus already guards `.clj`/`.cljs`/`.cljc`/`.bb` via `repl/parse-check-clojure`, leaving `.json` and `.edn` unguarded.
2. **Lossless Compaction Breadcrumbs (Pi / mini-SWE-agent / Anthropic Prompt-Cache Compaction):** In `v1.32.0`, Theseus added zero-loss tool output offloading (`state/tool-outputs/*.txt`) and exit-code diagnosis (`:aci/exit-hint`). However, inspecting `src/bb_agent/compression.clj` revealed that `summarize-tool-entry` dropped `:aci/offload-path` and `:aci/exit-hint` when `prune-old-tool-results` compacted older turns — severing the exact pointer needed to recover omitted outputs after compaction.
3. **Absorbed Live Production Fix (`bb-agent.stress`):** Yahoo Finance chart/quote endpoints began returning HTTP 429 from this host on `2026-12-04`, breaking the weekday morning macro stress check. A parallel session started migrating `stress.clj` to FRED CSV (`BAMLH0A0HYM2`, `VIXCLS`, `SP500`) + CNBC live quote fallback (`.VIX`, `.VIX3M`, `.SPX`); per `AGENTS.md` Rule 2, we audited, fixed the `#"\d{4}-\d{2}-\d{2}"` regex and dual-arity `spx-drawdown`, verified `12/12` tests + `0` lint warnings, and absorbed it into `v1.35.0`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (OpenCode, Pi, OpenHands) | Theseus `v1.34.0` | Gap & Impact |
|---|---|---|---|
| Pre-write syntax guard for code & structured data | Check-first validation on code + JSON/YAML/config edits before disk commit | Guards `.clj`/`.cljs`/`.cljc`/`.bb` only; `.json` & `.edn` write unvalidated | Broken `bb.edn` or `.json` lands on disk and crashes downstream tools |
| Compaction breadcrumb provenance | Preserves offload file handle & failure diagnosis across history pruning | `compression/summarize-tool-entry` drops `:aci/offload-path` and `:aci/exit-hint` | Zero-loss offload pointer lost once context compaction triggers |
| Macro stress data sources | Resilient public CSV + fallback quote endpoint | Yahoo Finance 429s from host (`stress.clj`) | Morning macro stress job emits fetch failure instead of calm/tripwire verdict |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **In-process `.json` (`cheshire`) + `.edn` (`clojure.edn`) pre-write guard** | 0ms latency, zero subprocesses, zero new deps, catches trailing garbage & unclosed delimiters before touching disk | Does not lint arbitrary JS/TS (avoids false positives on partial fixtures and subprocess latency) |
| **Preserve `:aci/offload-path` + `:aci/exit-hint` in `compression/summarize-tool-entry`** | 10-line pure data change; makes `v1.32.0` offload truly lossless across long multi-turn compactions | Adds ~40–80 chars to pruned breadcrumbs only when those keys are present |
| **Absorb & fix FRED + CNBC `stress.clj` migration** | Restores morning macro stress reliability with zero Yahoo dependency; honors `AGENTS.md` Rule 2 | FRED public CSV is a ~10-year window (documented explicitly in docstring & `source-plan`) |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| Pre-write `.json` & `.edn` syntax guard in `tool/file.clj` | 1 | 5 | 5 | **SHIP in `v1.35.0`** |
| Offload- & exit-hint-preserving compaction breadcrumbs in `compression.clj` | 1 | 5 | 5 | **SHIP in `v1.35.0`** |
| Absorb & verify FRED + CNBC `stress.clj` migration | 2 | 4 | 5 | **SHIP in `v1.35.0`** |
| External `node --check` subprocess on every `.js` write | 3 | 3 | 2 | **DEFER** (adds subprocess latency & temp-file I/O on every JS edit) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/tool/file.clj`:** Add pure `syntax-check-content [path content]` validating `.clj*`/`.bb` (via existing `repl/parse-check-clojure`), `.edn` (via `PushbackReader` + `clojure.edn/read` loop with `{:default tagged-literal}` catching trailing garbage), and `.json` (via `cheshire.core/parse-string` catching trailing garbage). Wire into both `write-file!` (non-append) and `edit-file!`, refusing malformed content before disk write with `:executed? false`.
2. **`src/bb_agent/compression.clj`:** Update `summarize-tool-entry` to append `" [saved: <path>]"` when `:aci/offload-path` is present and `" [hint: <summary>]"` when `:aci/exit-hint` is present.
3. **`src/bb_agent/stress.clj` + `test/bb_agent/stress_test.clj`:** Absorb verified FRED+CNBC migration (`source-plan`, `cnbc-quotes`, `cnbc-quote`, 1- & 2-arity `spx-drawdown`).
4. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj`:** Expand chaos suite from 37 to **39 probes** (`:write-file-json-edn-syntax-guard`, `:compaction-preserves-offload-handle`).
5. **`test/bb_agent/v135_check_first_compaction_test.clj` + `bb.edn`:** Red/Green TDD suite registered in `bb.edn`.
