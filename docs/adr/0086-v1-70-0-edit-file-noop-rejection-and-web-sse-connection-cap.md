# ADR 0086 — `edit_file` No-Op Rejection (`tool.file`) & Web Deck SSE Concurrent Connection Cap (`web`) (`v1.70.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.70.0` (108-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & 2026 Harness Research

2026 coding-agent harness & SSE streaming reliability analyses identified two concrete operational and long-horizon autonomy gaps in Theseus:

1. **Silent No-Op Edits in `edit_file` (`src/bb_agent/tool/file.clj`):**
   - When an LLM stutters and emits `edit_file` where `new_text` is identical to `old_text` (or where a line-range / hashline edit produces bytes identical to `original`), `apply-edit-transform` previously returned `{:ok true}`, rewrote identical bytes to disk, and reported success. The model then proceeded believing the edit landed when nothing actually changed.
2. **Unbounded Concurrent SSE Connections in Web Deck (`src/bb_agent/web.clj`):**
   - `handle-events` accepted unlimited `/api/events` SSE streams into `@sse-clients` with no concurrency ceiling. A browser tab storm or runaway reconnect loop could grow `@sse-clients` without bound, causing `broadcaster-loop!` to serialize and fan out full deck snapshots every second across arbitrary open sockets.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | Theseus `v1.69.0` | OpenCrabs / 2026 Hardened Harnesses | Gap |
|---|---|---|---|
| `edit_file` no-op detection (`old_text == new_text` or unchanged output) | Rewrites identical bytes and returns `:ok` | Rejects no-op edits with explicit diagnostic error before touching disk | Guard no-op in `apply-edit-transform` (`tool/file.clj`) |
| Web Deck `/api/events` SSE concurrent connection cap | Unbounded (`@sse-clients`) | Bounded concurrency cap (`503` + `Retry-After` before channel upgrade) | Add `max-sse-clients` (`32`) + `503 Retry-After: 5` in `web/handle-events` |
| Deterministic chaos coverage | 106 probes | 108+ probes | Add 2 probes → **108 probes** |

### 2.2 Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| `edit_file` no-op rejection (`:no-op? true`) | Eliminates silent no-op edits where an LLM thinks it fixed a bug without changing a byte; avoids unnecessary disk writes & mtime churn. | Clear error message (`"No-op edit: new_text is identical to existing content — no changes made."`) tells the model immediately to supply the intended change or skip editing. |
| `max-sse-clients` (`32`) + `503 Retry-After: 5` | Protects Web Deck CPU/memory against runaway tab storms or SSE exhaustion without dropping existing healthy sessions. | `32` concurrent tabs is generous for personal/team use; `max-sse-clients` is a `def` var tunable by tests or config. |

### 2.3 Complexity vs. Utility Matrix

| Option | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `edit_file` no-op rejection in `apply-edit-transform` | Trivial (~8 LOC) | High (stops silent LLM no-op drift on long-horizon tasks) | Very Low | **IMPLEMENT** |
| 2. `max-sse-clients` cap + `503 Retry-After: 5` in `web/handle-events` | Trivial (~8 LOC) | High (bounds SSE fan-out memory & CPU) | Very Low | **IMPLEMENT** |
| 3. Full AST-level semantic diff on every `edit_file` | High | Medium | Medium | **REJECT** |

---

## 3. Decision & Architecture

1. **`src/bb_agent/tool/file.clj`:**
   - In `apply-edit-transform`, wrap the transform result so whenever `(:ok res)` is true and `(= original (:content res))` (covering exact, fuzzy-lines, line-range, and hashline modes uniformly — plus fast-pathing `(= old_text new-s)` before scanning), return `{:error "No-op edit: new_text is identical to existing content — no changes made." :no-op? true}` and forward `:no-op? true` in `edit-file!`'s error metadata.
2. **`src/bb_agent/web.clj`:**
   - Add `(def max-sse-clients 32)`.
   - In `handle-events`, when `(and live? (>= (count @sse-clients) max-sse-clients))`, immediately return `503 {:error "too-many-sse-clients" :max max-sse-clients}` with `"Retry-After" "5"` before calling `server/with-channel`.
3. **108-Probe Chaos Suite:**
   - Add `:edit-file-rejects-noop-edits-without-rewriting` and `:web-deck-enforces-sse-connection-cap-with-503` to `src/bb_agent/chaos_probes_hardening.clj` (total **108** probes) and update `test/bb_agent/chaos_certification_test.clj`.
