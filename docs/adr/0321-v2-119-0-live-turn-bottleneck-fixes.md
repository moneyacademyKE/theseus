# ADR 0321 — Live-Turn Bottleneck Fixes: `blood-file-search` Bounded Early-Exit, `run_workflow` Stdout Capture & Round-Budget Cliff Nudge (`v2.119.0`)

- **Date:** 2026-12-28
- **Status:** Accepted & Shipped (`v2.119.0`)
- **Context:** Forensic inspection of live Telegram Flow Cards (`msg 2267`, `msg 2275`, `msg 2276`) surfaced three concrete runtime bottlenecks costing agents full turns and 15-second timeouts: (1) `blood_file_search` timed out at `15.3s` on `/Users/moe/theseus` (10,937 runtime lockfiles + multi-MB logs + no early-exit); (2) `run_workflow` swallowed `println` into the void when a script returned `nil`; (3) recon-heavy turns burned through their round budget without editing or without running targeted tests on new edits.

## Decision

1. **`blood-file-search` (`eb9f4dd`, `src/bb_agent/blood_file_search.clj`):**
   - Bounded file reads via `read_regular_bounded(path, max_bytes)` (default `1,048,576` B, configurable via `--max-bytes`).
   - Pruned noisy runtime/archive dirs (`locks`, `releases`, `hourly-release`, `code-snapshots`, `vendor`, `.blood`) alongside dot-dirs and build dirs.
   - Added deterministic sorted early-exit as soon as `total_matches > limit`, mirrored identically in the pure-Babashka fallback.
   - Live benchmark on `/Users/moe/theseus --ignore-case --limit 30`: **`15.3s` timeout → `281.02 ms`** (`~54×` faster).
2. **`run_workflow` Stdout Capture (`src/bb_agent/workflow.clj`):**
   - Bound `*out*` to a `StringWriter` inside SCI evaluation (restoring `parent-out` around external callbacks) with an `8,000`-char cap, attaching `:stdout` (and `:output` when `:result` is `nil`) so printed workflow output is always returned to the LLM.
3. **Round-Budget Cliff Nudge (`src/bb_agent/truncation.clj`, `src/bb_agent/core.clj`):**
   - Added `round-budget-cliff-nudge` wired into `core.clj`'s transient `:system` message seam, firing at most once per case at `round >= ceil(0.65 * max-rounds)` when either `edits = 0 & reads >= 6` or `edits > 0 & tests = 0`.

## Verification

- `blood-file-search` VM tests `7/7` + Babashka suites `18` tests / `265` assertions PASS.
- `workflow` + `codemode-v2` + `workflow-stdout-capture` suites `21` tests / `92` assertions PASS (absence-gated).
- `round-budget-cliff` + `pressure-nudge` + `reliability-sla` suites `18` tests / `99` assertions PASS.
- `bb lint` (`0/0`), `bb test-roster` (`374/374`, `0` ghosts, `0` run-but-not-required), `bb test:fast` PASS, `bb doctor` (`309` ADRs indexed), `bb certify` **`100/100 (Grade A+)`**.
