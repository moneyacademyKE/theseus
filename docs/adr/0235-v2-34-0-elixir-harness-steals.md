# ADR 0235 — Elixir/BEAM Harness Steals: Hash-Chained Forensic Receipts (`Current`), `inspect deps` + Secret-Redacted `bb logs` (`Tidewave`), and Cache-Safe Selective Context Pruning (`Brood Agent`) (`v2.34.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillars:** Pillar 1 (RDD), Pillar 3 (RSI), Pillar 4 (Agent Effectiveness)
- **Benchmark Bar:** OpenCrabs + Top Elixir/BEAM Harnesses (`Current`, `Tidewave`, `Brood Agent`, `Jido` — excluding `AlcaponeCoder` and `hermes-beam` per Rule 20)

## 1. Context & Decisions

Synthesizing the three highest-utility gaps from our Rich Hickey Gap Analysis of Elixir/BEAM harnesses:

1. **Tamper-Evident SHA-256 Hash-Chained Action Receipts (`Current`, `src/bb_agent/action_receipts.clj`, `bb receipts verify`):**
   - `append-receipt!` acquires a per-file lock, reads the last line's `:receipt/hash` (or `"genesis"`), stamps `:receipt/prev-hash` + `:receipt/hash` (SHA-256 over canonical sorted payload), and appends atomically (`0600`).
   - `verify-chain` scans monthly JSONL receipt files, skips legacy pre-`v2.34.0` unhashed rows cleanly, and verifies every hashed row's hash and `prev-hash` linkage fail-closed (`{:ok? bool :checked N :legacy M :breaks [...]}`).
   - Exposed via `bb receipts [verify|tail]`.

2. **Dependency-Pinned Runtime Introspection & Secret-Redacted Daemon Log Tail (`Tidewave`, `src/bb_agent/repl_retest.clj`, `src/bb_agent/logs.clj`, `bb logs`):**
   - `repl_eval {:action "inspect" :kind "deps"}` returns exact workspace `bb.edn` `:deps`, `:pods`, `:paths`, Babashka version, Java/GraalVM version, OS/arch, and loaded project namespace count in 1 live call.
   - `src/bb_agent/logs.clj` (`tail-logs`, `format-logs`, `bb logs [telegram|schedule|all] [--lines N] [--errors]`) reads runtime daemon logs and dead-letter counts with mandatory `session/redact-secrets` and zero shell commands.

3. **Cache-Safe Selective Mid-Turn Context Self-Pruning (`Brood Agent`, `src/bb_agent/compression_budget.clj`, `src/bb_agent/compression.clj`):**
   - `prune-selected-tool-outputs` collapses bulky resolved `:tool` / tool-result messages (`>= :min-chars`, optional `:indices` / `:tool-names`) into 1-line `tool-breadcrumb` tombstones while strictly protecting `:system`/`:user` messages, the last `:protect-recent` messages, and any message inside `:cache-prefix-end` (unless `:allow-cache-bust? true`), returning exact `{:messages :pruned-indices :pruned-count :saved-chars :cache-prefix-untouched?}`.

## 2. Verification Plan
- **Unit suite:** `test/bb_agent/elixir_steals_test.clj` (registered in `bb.edn`, `291/291`) covering all 3 capabilities including tamper detection on modified/deleted receipt lines, `inspect deps`, secret-redacted `logs/tail-logs`, and cache-prefix-safe selective tool pruning.
- **Chaos probes (`269`–`271`):**
  - `:action-receipts-sha256-chain-verifies-clean-and-catches-tampering`
  - `:repl-inspect-deps-and-logs-tail-return-pinned-deps-and-redacted-logs`
  - `:selective-context-pruning-collapses-bulky-tools-while-protecting-cache-prefix`
