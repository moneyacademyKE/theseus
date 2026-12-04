# ADR 0058 — `v1.42.0`: Shell Child-Process Secret Environment Isolation, Timeout Provenance & `browser_cli` SSRF Parity

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.42.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source coding harnesses (`OpenHands`, `OpenCode`, `bashkit`, safe CLI wrapper pattern) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 harness execution-safety research paired with a full file read of `src/bb_agent/tool/process.clj` (`AGENTS.md` Rule 4) surfaced three concrete gaps:

1. **Unfiltered Host Secret Env Inheritance (`tool/process.clj`):** `run-shell!` spawned `sh -c <cmd>` with the full parent daemon environment intact, exposing `OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `TELEGRAM_BOT_TOKEN`, `AWS_SECRET_ACCESS_KEY`, `THESEUS_WEB_PASSWORD`, and similar daemon secrets to every shell subprocess — even though `v1.37.0` scrubs stdout after the fact, defense-in-depth requires never handing secrets to child shells in the first place (e.g., against `curl -d "$OPENAI_API_KEY"` or file writes).
2. **Missing `:timed-out? true` Provenance (`tool/process.clj`):** When `run-shell!` hit its timeout and ran `p/destroy-tree`, the returned error map omitted `:timed-out? true`, forcing downstream diagnostics to string-match `"Timed out"`.
3. **`browser_cli` SSRF Parity (`autonomy_wiring.clj`):** `v1.41.0` wired `security/check-url-ssrf` for `browser_read` and `a2a_task`, but `tool/process.clj` also exposes `browser_cli` taking `:url`. Adding `"browser_cli"` to the SSRF-guarded set closes the gap.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Harnesses (Safe CLI Wrapper, OpenHands, OpenCode) | Theseus `v1.41.0` | Gap & Impact |
|---|---|---|---|
| Child-process secret env stripping | Strips provider/cloud/bot secret env vars before `exec` while preserving `PATH`/`HOME`/`GIT_*` | Inherits full parent daemon `System/getenv` | Child shell can exfiltrate daemon API keys without printing them to stdout |
| Structured timeout flag | Explicit `:timed-out? true` + tree kill | Calls `p/destroy-tree`, omits `:timed-out? true` | Downstream handlers must match prose error strings |
| `browser_cli` SSRF guard | Uniform SSRF gate across all URL-fetching tools | Covered `browser_read` & `a2a_task`; missed `browser_cli` | `browser_cli` bypassed SSRF guard |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Pure `sanitized-shell-env [env-map]` stripping known secret/API-key/token/password env vars** | 0ms, zero new deps, preserves `PATH`/`HOME`/`LANG`/`TMPDIR`/`GIT_*`/`SSH_AUTH_SOCK`, blocks secret exfiltration before child process even starts | Commands explicitly needing a stripped key must pass or configure it intentionally (security-first default) |
| **Add `"browser_cli"` to SSRF-guarded tool set + `:timed-out? true` on shell timeout** | 2-line uniform hardening across all URL tools and timeout receipts | None |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| `sanitized-shell-env` in `tool/process.clj` + `:timed-out? true` | 1 | 5 | 5 | **SHIP in `v1.42.0`** |
| `browser_cli` SSRF parity in `autonomy_wiring.clj` | 1 | 4 | 5 | **SHIP in `v1.42.0`** |
| Full Docker container per shell invocation | 5 | 4 | 1 | **DEFER** (breaks local macOS repo/launchctl workflows & zero-new-deps rule) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/tool/process.clj`:**
   - Add pure `secret-env-key? [k]` and `sanitized-shell-env [env-map]` stripping daemon LLM/bot/cloud secret env vars (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `GEMINI_API_KEY`, `GOOGLE_API_KEY`, `OPENROUTER_API_KEY`, `DEEPSEEK_API_KEY`, `TELEGRAM_BOT_TOKEN`, `AWS_SECRET_ACCESS_KEY`, `AWS_SESSION_TOKEN`, `THESEUS_WEB_PASSWORD`, `THESEUS_AUTH_TOKEN`, plus any key matching `(?i).*(_SECRET|_API_KEY|_BOT_TOKEN|_PASSWORD)$`).
   - Pass `:env (sanitized-shell-env (System/getenv))` to `p/process` in `run-shell!`.
   - Include `:timed-out? true` on timeout error results.
2. **`src/bb_agent/autonomy_wiring.clj`:**
   - Include `"browser_cli"` in the SSRF-guarded URL tool set `#{"browser_read" "browser_cli" "a2a_task"}`.
3. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v142_shell_env_hygiene_test.clj`:**
   - Expand chaos suite from 51 to **53 probes** (`:shell-env-strips-daemon-secrets`, `:pre-tool-gate-blocks-ssrf-browser-cli`).
