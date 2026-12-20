# ADR 0228 — v2.27.0: Portable Session Teleport (`bb sessions export` & `bb sessions import`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness (ported from `davidondrej/cloudroom` Session Teleport; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

Theseus stores session turns in `state/sessions/<id>.edn` and session metadata (model, cwd, timestamps) in `state/session-metadata/<id>.edn`, with no single-file portable format to freeze, verify, transfer, and resume a live session across machines.

## 2. Rich Hickey Gap Analysis

| Capability | Cloudroom Teleport | Theseus `v2.26.0` | Theseus `v2.27.0` (`export-session!` / `import-session!`) |
|---|---|---|---|
| **Freeze session turns + metadata** | Rust daemon stream | Manual file copy | Single GZIP `.edn.gz` bundle (`:turns` + `:metadata`) |
| **Integrity verification on import** | Transport TLS | None | Mandatory SHA-256 payload digest check (fail-closed on tamper/corruption) |
| **Secret scrubbing on export** | N/A | N/A | Default `session/redact-secrets` on turn text (`:redact? true`) |
| **Collision-safe rename on import** | Server UUID | N/A | Refuses overwrite by default; supports `--as <new-id>` and `--overwrite` |
| **Zero daemon / zero new deps** | No (Rust + GUI) | Yes | Yes (JDK `GZIPInputStream`/`GZIPOutputStream` + `MessageDigest`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **SHA-256-verified `.edn.gz` bundle in `session_search.clj`** | 1 | 4 | One-command Mac ↔ Server session handoff & backup; fails closed on corrupted/tampered archives | Does not bundle uncommitted git tree changes (keep pure session state separate from git) |

## 4. False-Positive & Latency Risk Check

- **Path safety:** Rejects session IDs containing `/`, `\`, or `..`.
- **Tamper safety:** `import-session!` recomputes SHA-256 over `(pr-str (:bundle/payload ...))` before touching disk.

## 5. Recommendation

Add `export-session!`, `import-session!`, and `bb sessions export|import` to `src/bb_agent/session_search.clj`, add unit tests in `test/bb_agent/session_search_test.clj`, and add deterministic chaos probe `:session-teleport-exports-verifies-sha256-and-imports-cleanly` (`262/262`).
