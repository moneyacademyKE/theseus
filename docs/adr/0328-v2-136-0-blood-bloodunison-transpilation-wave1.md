# ADR 0328 — Babashka → Blood & BloodUnison Transpilation Wave 1 (`v2.136.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.136.0`)
- **Context:** Profiling all `265` Clojure source files in `src/bb_agent/` (`78` pure-compute, `95` local-fs-scan, `67` host-io-heavy, `25` Blood wrappers) established the empirical break-even rule: cold native Blood `0.0.28` binaries win decisively on corpus scans and large parsers (`>= 25 ms`), warm persistent BloodUnison (`--json` NDJSON) wins for pure deterministic state/policy algebras needing HM types and content-addressed hashes, and single-shot `< 2 ms` helpers (`redact.clj` `0.84 ms`, `rtk.clj` `0.87 ms`) plus host-IO modules stay in Babashka.

## Decision

Ship Wave 1 across **Track A (3 Native Blood `0.0.28` kernels)** and **Track B (2 BloodUnison policy modules)** via a 4-worker parallel swarm, each with 100% parity tests and graceful Babashka fallback:

1. **`blood-knowledge` (`/Users/moe/blood-knowledge` `582854f`, `9/9` VM tests):**
   - Installed `/Users/moe/.local/bin/blood-knowledge`; wired via `src/bb_agent/blood_knowledge.clj` into `src/bb_agent/knowledge.clj` (`guard-coverage-summary` fast path).
   - **Measured speedup (real brain + `src/`):** `2,362.83 ms` → **`10.71 ms`** wired (**`220.6×` faster**); full CLI `bb knowledge guards` `2,538.41 ms` → **`163.23 ms`** (**`15.5×` faster**).
2. **`blood-session-search` (`/Users/moe/blood-session-search` `58139da`, `8/8` VM tests, `0` lint):**
   - Installed `/Users/moe/.local/bin/blood-session-search`; wired via `src/bb_agent/blood_session_search.clj` into `src/bb_agent/session_search.clj` with inline secret redaction (`sk-`, `ghp_`, `xoxb-`, `bot<id>:<token>`, `AIza`).
   - **Measured speedup (`475` session `.edn` files / `66.6 MB`):** full-corpus scan `887.31 ms` warm Babashka (`1,594.55 ms` cold) → **`87.75 ms` CLI / `109.43 ms` wired** (**`8.1×`–`18.2×` faster**).
3. **`blood-clj-delims` (`/Users/moe/blood-clj-delims` `bfac064`, `10/10` VM tests):**
   - Installed `/Users/moe/.local/bin/blood-clj-delims`; wired via `src/bb_agent/blood_clj_delims.clj` into `src/bb_agent/clj_delims.clj` **only for sources `>= 20,000` chars** so small files keep `< 1 ms` in-proc Babashka.
   - **Measured speedup (`src/bb_agent/core.clj`, `113,249` chars):** `37.46 ms` median Babashka → **`4.14 ms` median** end-to-end (**`9.1×` faster**).
4. **BloodUnison Policy Pilot (`resources/bloodunison/flow_orb.bu` `144` LOC + `context_budget.bu` `102` LOC + `src/bb_agent/blood_unison_policies.clj`):**
   - Runs over persistent `bloodunison --json` NDJSON session with deterministic content-addressed SHA hashes (`flow-orb-phase` `2e884f82…`, `cb-evaluate-budget` `187df87c…`), **`1.333 ms` median** (`0.427 ms` min) warm eval over 50 calls, 100% parity across all `57` mapped `flow_orb` tools and exact `Math/round` `context_budget` thresholds, plus graceful Babashka fallback.

## Verification

- All 4 new suites rostered in `test/bb_agent/unit_runner.clj` (`412/412`, `0` never-run, `0` ghost).
- `bb lint`: exit `0` (`errors: 0, warnings: 0`).
- `bb test:bb-agent`: exit `0` (`0` failures, `0` errors).
- `bb doctor`: `:docs-drift` `[OK]`.
- `bb certify`: **`100/100 (Grade A+)`**.
