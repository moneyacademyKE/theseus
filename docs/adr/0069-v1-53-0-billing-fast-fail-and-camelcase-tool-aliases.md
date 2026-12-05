# ADR 0069 — Fail-Fast `:billing` Error Classification & Cross-Harness `camelCase` Tool Parameter Aliases (`v1.53.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Target Release:** `v1.53.0`
- **Benchmark Bar:** OpenCrabs + 2026 coding agent harnesses (Claude Code, Codex CLI, OpenCode, Cline, OpenRouter best practices)

## 1. Context & Problem Statement

Auditing `bb-agent.error-classifier`, `bb-agent.retry`, `bb-agent.fallback`, and `bb-agent.tool.common` against 2026 multi-provider agent harness patterns revealed two concrete friction points:

1. **Complecting Billing/Quota Exhaustion with Transient Rate Limits (`error_classifier.clj:20`):**
   `error_classifier/patterns` grouped `"402"` and `"quota"` inside `[:rate-limit ...]`, which `retryable?` treats as retryable. When a provider returns HTTP `402 Payment Required`, `429 insufficient_quota`, `spend_limit_exceeded`, `billing_hard_limit`, or `credit balance is too low`, `retry/with-retries` burned 3 full attempts + exponential backoff sleeps (~5–30s) on a terminal billing wall before `fallback/try-chain` could fail over to the backup provider.
2. **`camelCase` & Shell Parameter Alias Drift (`tool/common.clj:132–141`):**
   `tool.common/param-aliases` normalized `snake_case` aliases (`:file_path`, `:old_string`, `:new_string`, `:command`), but lacked `camelCase` and common shell aliases (`:filePath`, `:oldText`, `:newText`, `:replaceAll`, `:startLine`, `:endLine`, `:timeout`, `:timeout_ms`, `:workdir`, `:working_dir`) routinely emitted by models trained on Claude Code, Cline, OpenCode, and Codex tool schemas.

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Differences

| Capability | OpenCrabs (Bar) | Claude Code / OpenCode / OpenRouter Harnesses (2026) | Theseus `v1.52.0` | Theseus `v1.53.0` (Target) |
|---|---|---|---|---|
| **Transient `429` / `529` retry + `Retry-After` + jitter** | Yes | Backoff + full jitter + `Retry-After` | Yes (`retry.clj` + `provider.clj`) | Preserved |
| **Terminal `402` / `insufficient_quota` / `spend_limit_exceeded` / `credit balance is too low`** | Fail fast → fallback | Classify terminal billing separately from RPM/TPM 429 | **Classified as retryable `:rate-limit` (burns 3 retries + backoff)** | **Classified as non-retryable `:billing` (fails fast on attempt 1 → immediate fallback failover)** |
| **Schema-driven `snake_case` tool param aliases** | Yes | Parameter normalizer | Yes (`file_path`, `old_string`, `command`) | Preserved |
| **`camelCase` & shell param aliases (`filePath`, `oldText`, `newText`, `startLine`, `endLine`, `replaceAll`, `timeout`, `timeout_ms`, `workdir`, `working_dir`)** | Normalized | Cross-model coercion | **Dropped/ignored → validation errors or default timeout** | **Mapped cleanly to canonical schema keys when canonical key is absent** |

### 2.2 Feature Explanation, Benefits & Trade-offs

1. **Dedicated `:billing` Error Category (`error_classifier.clj`):**
   - *How it works:* Insert `[:billing ["402" "insufficient_quota" "insufficient quota" "billing_hard_limit" "spend_limit_exceeded" "spend limit" "credit balance is too low" "out of credits" "payment required"]]` immediately after `:auth` and **before** `:rate-limit`. Because `retryable?` only retries `#{:rate-limit :infra}`, `:billing` exits `retry/with-retries` on attempt 1 (`:outcome :non-retryable :kind :billing`), allowing `fallback/try-chain` to immediately rescue the turn on the next configured provider while stamping `:fallback/kind :billing` for telemetry.
   - *Benefits:* Eliminates 5–30s dead backoff stalls when a provider account runs out of credit; makes billing failures distinct from transient RPM/TPM throttling in RSI and fallback ledgers.
   - *Trade-offs:* None — a hard billing limit never self-heals within a 15-second retry loop.
2. **Expanded Schema-Gated `param-aliases` (`tool/common.clj`):**
   - *How it works:* Add `:filePath :path`, `:oldText :old_text`, `:newText :new_text`, `:replaceAll :replace_all`, `:startLine :start_line`, `:endLine :end_line`, `:timeout :timeout-ms`, `:timeout_ms :timeout-ms`, `:workdir :cwd`, `:working_dir :cwd` to `param-aliases`. `alias-args` only rewrites when `(contains? schema canonical)` and the canonical key is not already present, and `heal-args` still coerces stringified integers/booleans afterward (e.g., `{:startLine "5" :replaceAll "true"}` → `{:start_line 5 :replace_all true}`).
   - *Benefits:* Prevents avoidable tool-error retry loops when routers (`infered/auto`) switch between model families with different parameter naming habits.
   - *Trade-offs:* Zero — canonical keys always win, and tools whose schema lacks the canonical key are untouched.

### 2.3 Complexity vs. Utility Matrix

| Candidate | Power / New Capability | Speed to Ship | Complexity Added | Risk / Trade-off | Weighted Verdict |
|---|---|---|---|---|---|
| **Fail-fast `:billing` classification (`402`, `insufficient_quota`, etc.)** | **9/10** (instant failover on billing caps + clean telemetry) | **10/10** (~6 LOC in `error_classifier.clj`) | **1/10** (pure data pattern row) | Zero — transient 429s stay `:rate-limit` | **SHIP NOW** |
| **Expanded `camelCase` + shell `param-aliases`** | **8/10** (cuts cross-model tool-call friction on `infered/auto`) | **10/10** (~10 LOC pure map entries in `tool/common.clj`) | **1/10** (schema-gated, idempotent) | Zero | **SHIP NOW** |
| **Per-provider token-bucket client-side rate limiter** | 5/10 | 4/10 | 7/10 | Medium — duplicates upstream router (`infered`) | **DEFER** |

## 3. Decision & Implementation Plan

1. **Red/Green TDD:** Add `test/bb_agent/v153_billing_fast_fail_and_param_aliases_test.clj` (registered in `bb.edn`) verifying:
   - `ec/classify` maps `402`, `429 insufficient_quota`, `spend_limit_exceeded`, `credit balance is too low` to `:billing` with `(ec/retryable? ...) => false`, while transient `429 rate limit exceeded` remains `:rate-limit` (`retryable? => true`).
   - `retry/with-retries` fails fast on attempt 1 (0 sleeps) for `:billing`, and `fallback/try-chain` immediately rescues on the backup provider with `:fallback/kind :billing`.
   - `tool.common/heal-args` maps `camelCase` and shell aliases (`filePath`, `oldText`, `newText`, `startLine`, `endLine`, `replaceAll`, `timeout_ms`, `workdir`) and chains type coercion (`"5"` → `5`, `"true"` → `true`) without overriding explicit canonical keys.
2. **Implementation:** Update `src/bb_agent/error_classifier.clj` and `src/bb_agent/tool/common.clj`.
3. **Chaos Certification:** Add 2 deterministic probes in `src/bb_agent/chaos_probes_ops.clj` (72 → **74 probes**):
   - `:billing-quota-error-fails-fast-without-retry`
   - `:tool-heal-maps-camelcase-and-shell-param-aliases`
4. **Verification & Certification:** Full bare sweep (`bb lint`, `bb test-roster`, `bb anti-slop`, `bb chaos`, `bb test:fast`, `e2e.*`, `bb test:bb-agent`, `bb certify` `100/100 Grade A+`).
