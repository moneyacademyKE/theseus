# ADR 0214 — v2.13.0: Readable PII-Free Failure-Signature Labels (`:failure/label`) & Probe-Clean RSI Clustering

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Benchmark Bar:** OpenCrabs + SICA / RRSI failure-signature-to-proposer loops (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Live inspection of `/Users/moe/theseus/state/receipts/2026-12.jsonl` (`31,301` rows, `1,746` real failed tool receipts) and `(rsi/analyze)` revealed two concrete RSI blind spots:

1. **Un-invertible Failure Hashes:** `action_receipts/failure-key` normalizes raw errors with `normalize-signature-text` (stripping URLs, emails, UUIDs, quoted strings, paths, hex IDs, and numbers), SHA-256 hashes the normalized string into 16 hex chars, and **discards the normalized shape**. As a result, all top 5 live RSI opportunities surface as opaque hashes (`shell:858a753bf0ab0a3d` × 359, `shell:3703738a445d03af` × 235, `bb_eval:054fd0f813221b52` × 43, `run_workflow:fd9196645d44761c` × 40, `read_file:92be84794dd1b1dd` × 39) — neither operator nor proposer can tell what defect class occurred without manually hunting through session logs.
2. **Inconsistent Probe-Session Filtering:** `rsi/evidence-inputs` filters out `excluded-session-prefixes` (`chaos*`, `sess-*`, `dogfood-*`, etc.) from receipt rows, whereas `rsi/digest` called `(receipts/failure-clusters {:limit 10})` without applying `probe-session?` — leaving a drift seam where probe/fixture receipts could pollute `digest.md` and `analyze` opportunities.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs RSI | SICA / RRSI Research Harnesses | Theseus `v2.12.0` | Theseus `v2.13.0` (`:failure/label` + probe-clean clustering) |
|---|---|---|---|---|
| **PII-free failure clustering** | Raw log grep | Full trace storage (PII/secret risk) | SHA-256 `:failure/key` only (opaque) | `:failure/key` + secret-redacted, PII-stripped `:failure/label` (`<= 96` chars) |
| **Readable RSI proposals** | Manual triage | LLM summarizer over raw traces | Opaque hash (`shell:858a753bf0ab0a3d`) | Hash + normalized shape (`shell:858a753bf0ab0a3d ("exit <n>: command not found")`) |
| **Digest markdown table** | None | JSON report | `failure-key \| tool \| count` | `failure-key \| tool \| count \| label` |
| **Probe-session exclusion parity** | N/A | Separate eval split | Filtered in `evidence-inputs`, unfiltered in `digest` | Single `probe-session?` filter shared across `digest`, `analyze`, and `evidence-inputs` |
| **Backward compatibility** | N/A | Schema migration | 31,301 existing receipts | 100% compatible — legacy receipts without `:failure/label` render `"-"` and keep exact `:failure/key` |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **`failure-label` (`session/redact-secrets` + `normalize-signature-text`, max 96 chars)** | 1 | 5 | Zero LLM cost, strictly secret- and PII-free, immediately names every recurring defect class in `digest.md` and `brain/improvements.md` | Slightly larger JSONL receipt line (~40–100 bytes on failures only; 0 bytes on `:ok? true` rows) |
| **Unify `probe-session?` filtering in `rsi/digest`** | 1 | 4 | Closes the drift seam between `digest` and `evidence-inputs` so chaos/fixture runs never pollute RSI proposals | Requires reading `read-receipt-sample` once inside `digest` (same cost as `failure-clusters`) |

## 4. False-Positive & Latency Risk Check

- **PII & Secret Safety:** `failure-label` runs `session/redact-secrets` BEFORE `normalize-signature-text` (which strips URLs, emails, UUIDs, quoted strings, file paths, hex IDs, and numbers), then caps to `96` chars and strips pipe/newline characters so markdown tables cannot break.
- **Latency:** Pure regex pass runs ONLY on failed tool calls (`ok? false`); zero overhead on successful tool calls.

## 5. Recommendation

1. Add `failure-label` to `src/bb_agent/action_receipts.clj`, persist `:failure/label` in `append-receipt!` on failed calls, and propagate `:failure/label` in `cluster-failures`.
2. Filter `probe-session?` on receipt rows inside `rsi/digest`, render the `label` column in `rsi/write-digest!`, and include `(:failure/label c)` in `rsi/failure-signature-opportunities` (`:label`, `:detail`, `:suggestion`).
3. Promote unit tests in `test/bb_agent/rsi_empirical_test.clj` and deterministic chaos probe `:rsi-receipts-persist-pii-free-readable-labels-and-exclude-probes` (`248/248`).
