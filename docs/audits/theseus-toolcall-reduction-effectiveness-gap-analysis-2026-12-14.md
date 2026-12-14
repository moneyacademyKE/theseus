# Rich Hickey Gap Analysis: Reducing Tool Calls While Increasing Harness Effectiveness (`2026-12-14`)

## 1. Empirical Production Baseline (15,850 Real Tool Calls)

Measured directly from `/Users/moe/theseus/state/receipts/*.jsonl` (15,850 calls):

| Tool | Calls | Share | Dominant Sequential Bigram | Count |
|---|---:|---:|---|---:|
| `shell` | 7,203 | **45.4%** | `shell → shell` | **5,242** |
| `bb_eval` | 3,407 | **21.5%** | `bb_eval → bb_eval` | **2,368** |
| `read_file` | 2,552 | **16.1%** | `read_file → read_file` | **1,090** |
| `repl_eval` | 647 | 4.1% | `repl_eval → repl_eval` | 280 |
| `edit_file` | 563 | 3.6% | `edit_file → shell` / `read_file → edit_file` | 208 / 176 |
| `search` | 350 | 2.2% | `shell ↔ read_file` ping-pong | **1,421** |
| `write_file` | 307 | 1.9% | `shell ↔ bb_eval` ping-pong | **1,055** |
| `run_workflow` (Code Mode) | **68** | **0.4%** | *(severely underused)* | — |

**Core empirical insight:** Just **three tools (`shell`, `bb_eval`, `read_file`) account for 83.0% (13,162 / 15,850)** of all production tool calls, and **60%+ of all transitions are sequential same-tool chains** (`shell→shell`, `bb_eval→bb_eval`, `read_file→read_file`). Meanwhile, Code Mode (`run_workflow`) is at **0.4%** because classic 32-tool schemas drown it out and individual tools lack batch/compound primitives.

---

## 2. Seven High-Leverage Interventions: Feature-Set & Trade-off Matrix

| # | Intervention | Target Burn Pattern | Current Theseus (`v1.131.0`) | Proposed Upgrade | Estimated Call Reduction | Accuracy Impact |
|---|---|---|---|---|---|---|
| **1** | **Batch Multi-File `read_file` (`paths: [...]`)** | `read_file → read_file` (1,090×) | Single `path` per call | Accept `paths: [{path, start_line, end_line}]` in one call with per-file budget | **-40% to -60%** on read phases | **Higher** (full cross-file view in 1 turn; fewer stale reads) |
| **2** | **Batch `shell` (`commands: [...]`) + Failure Footprint Extractor** | `shell → shell` (5,242×) | Single `command` string | Accept `commands: [...]` (sequential, `fail_fast` default) + auto-extract `file:line` & failing assertion on non-zero exit | **-45% to -65%** on shell chains | **Higher** (stops `sed`/`tail` hunting loops; deterministic receipts) |
| **3** | **Compound `edit_file` / `clj_edit` + `verify_cmd` + Fuzzy-Match Context on Miss** | `edit_file → shell` (208×) + retry thrashing | Separate edit, then separate shell test; miss returns bare error | Optional `verify_cmd` runs inline and returns `{diff, verify}`; `old_text` miss returns **±15 lines around closest fuzzy match** | **-35% to -50%** on edit-verify loops | **Much Higher** (zero blind retries; instant feedback) |
| **4** | **Turn-0 Deterministic Context Prefetching** | Initial 4–6 call orientation (`git_status`, `list_files`, `read_file`) | Injects repo beads + brainfiles only | Zero-LLM-call extractor parses file paths/namespaces named in user prompt and pre-injects `git status --short` + mentioned file outlines/slices | **-3 to -5 calls/turn** (0-call warmup) | **Higher** (grounded on round 1 before first tool call) |
| **5** | **Warm In-Process `bb_eval` (or Auto-Promote to Sticky SCI)** | `bb_eval → bb_eval` (2,368×) | Spawns cold `bb` subprocess every call; loses defs | Persistent per-session warm SCI context (like `repl_eval`) or multi-expr batching; zero cold-start loss | **-30% to -50%** on eval streaks | **Higher** (preserves exploratory bindings & state) |
| **6** | **Default `:tools/mode :hybrid` + Streak-to-CodeMode Nudger** | 32-tool schema bloat (6,881 tok/round) + 0.4% `run_workflow` usage | `:classic` default (32 tools); `tool_efficiency` checks `bb_eval` streaks only | Make `:hybrid` (7 tools, -78% schema tok) default for strong models; nudge `shell→shell`/`read_file→read_file` ≥3 streaks toward `run_workflow` `(parallel ...)` | **-25% to -40%** total rounds + **-78% schema tokens** | **Higher** (research: 5–10 tools maximizes selection accuracy to ~95%+) |
| **7** | **Semantic `search` with Context Window (`context_lines` + `read_matches`)** | `search → read_file` ping-pong | Returns matching lines only, forcing follow-up `read_file` | Optional `context_lines: 5` returns surrounding code directly in `search` output | **-30%** on search-then-read chains | **Higher** (immediate surrounding context, fewer misses) |

---

## 3. Complexity vs. Utility Matrix

| Intervention | Implementation Complexity | Maintenance Risk | Call-Reduction Leverage | Accuracy Gain | Priority |
|---|---|---|---|---|---|
| **1. Batch `read_file` (`paths`)** | Very Low (~35 LOC) | Near Zero | Very High (1,090 bigrams) | High | **P0 — Ship First** |
| **2. Batch `shell` (`commands`) + Failure Footprint** | Low (~55 LOC) | Low | **Extreme (5,242 bigrams!)** | Very High | **P0 — Ship First** |
| **3. Compound `edit_file` (`verify_cmd` + fuzzy-miss ±15 lines)** | Low (~60 LOC) | Low | High (edit-test-retry loops) | **Extreme** | **P0 — Ship First** |
| **4. Turn-0 Prompt Path/Git Prefetcher** | Low (~70 LOC) | Low | High (saves 3–5 calls every turn) | High | **P1 — Ship Next** |
| **7. `search` `context_lines`** | Very Low (~20 LOC) | Near Zero | Medium-High | Medium-High | **P0 — Ship First** |
| **6. `:hybrid` Default + Streak-to-CodeMode Nudger** | Very Low (~30 LOC) | Low | Very High (token + round multiplier) | High | **P1 — Ship Next** |
| **5. Warm `bb_eval` Session** | Medium (~90 LOC) | Medium (isolation edge cases) | High (2,368 bigrams) | Medium | **P2 — After P0/P1** |

---

## 4. Weighted Recommendation

**Weights:** Measured Production Call Reduction (**40%**) · Accuracy / Error Reduction (**30%**) · Simplicity & Zero-Dep Fit (**20%**) · Delivery Speed (**10%**).

| Bundle | Call Reduction (40%) | Accuracy (30%) | Simplicity (20%) | Speed (10%) | Weighted Score |
|---|---|---|---|---|---|
| **Wave 1 (P0 Compound ACI: Batch `read_file`, Batch `shell` + footprint, `edit_file` `verify_cmd` + fuzzy-miss context, `search` `context_lines`)** | **9.5** | **9.5** | **9.5** | **9.5** | **9.50 (Immediate Winner)** |
| **Wave 2 (Turn-0 Prompt Prefetcher + `:hybrid` Default + `shell`/`read_file` Streak-to-CodeMode Nudger)** | 8.5 | 9.0 | 8.5 | 8.5 | **8.65 (#2)** |
| **Wave 3 (Warm `bb_eval` Sticky Session)** | 7.5 | 7.0 | 6.5 | 7.0 | **7.10 (#3)** |

### Actionable Recommendation
Ship **Wave 1 + Wave 2 together** (~250 LOC total, zero new dependencies, directly attacking **83% of all 15,850 production tool calls**):
1. **Batch `read_file`** (`paths: [...]`) — kills `read_file → read_file` (1,090×).
2. **Batch `shell`** (`commands: [...]`) + structured failure footprint — kills `shell → shell` (5,242×).
3. **Compound `edit_file`** (`verify_cmd` inline + ±15-line fuzzy-match context on `old_text` miss) — kills edit→test→re-read thrashing.
4. **`search` `context_lines`** — kills `search → read_file` ping-pong.
5. **Turn-0 Deterministic Prefetcher** (`git status --short` + mentioned file outlines before round 1) — kills 3–5 warmup calls on every turn.
6. **`tool_efficiency` streak nudger** for `shell`/`read_file` ≥3 streaks → steers into `run_workflow` (`t/*` Code Mode) or batch params.
