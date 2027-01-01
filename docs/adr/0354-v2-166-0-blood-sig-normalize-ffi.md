# ADR 0354 — Wave 16 Native Blood `blood_sig_normalize` FFI Kernel (`v2.166.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.166.0`)
- **Builds On:** ADR 0351 (`v2.163.0`), ADR 0353 (`v2.165.0`)

## Context

`bb-agent.action-receipts/normalize-signature-text` runs 10 sequential string/regex passes (`lowercase -> URL -> email -> UUID -> quoted -> path -> hex -> int -> ws collapse -> trim`) on tool errors and multi-line stack traces to produce PII-free `:failure/key` and `:failure/label` signatures for RSI clustering.

## Decision

Extend `/Users/moe/blood-sig-norm` (`libblood_sig_norm.dylib`, `168,244` bytes arm64 `--release --emit cdylib`) with a second exported symbol `@export("blood_sig_normalize")` (keeping `_blood_claimed_actions_mask` intact, leniently bound in `blood_sig_norm.clj`), authored end-to-end by Theseus (`infered-router / auto`):
- Grow-and-retry C ABI returning exact needed output length (handling expansion such as `5 -> <n>`).
- `SIG_ABSTAIN = 1<<63` sentinel on any non-ASCII byte (`>= 0x80`) so locale-sensitive Unicode `toLowerCase` cleanly falls back to `normalize-signature-text-clj` rather than guessing.
- Preserves `normalize-signature-text-clj` verbatim as fallback; `failure-label`, `failure-key`, and `append-receipt!` inherit the native kernel automatically.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood check` (`ok`), `blood lint` (`0` findings), `blood test` (`18/18` passed), `blood build --release --emit cdylib` (`168,244` bytes, sha256 verified source ↔ installed).
- **clj-kondo (`blood_sig_norm.clj`, `action_receipts.clj`, `blood_sig_norm_test.clj`):** `errors: 0, warnings: 0`.
- **Combined suites (`blood-sig-norm-test`, `rsi-empirical-test`, `test-support-live-test`):** `Ran 38 tests containing 463 assertions. 0 failures, 0 errors.` (43-case parity corpus, `:capacity 16` overflow, non-ASCII abstention, PII-leak check).
- **Benchmark (500 steady-state calls):**
  - 561-byte multi-line stack trace: `24.63–27.98 µs/call` native vs `180.62–296.09 µs/call` Clojure (**`7.33×–10.58×` speedup**).
  - 36-byte short error: `26.0 µs/call` native vs `9.1 µs/call` Clojure (`0.35×` — documented flat ~25 µs FFI transition floor).

## Consequences

- `libblood_sig_norm.dylib` now accelerates both hot paths of `action_receipts.clj` (`claimed-actions` at `4.1–4.3×` and `normalize-signature-text` at `7.3–10.6×` on real stack traces) with zero new `.dylib` files or `bb.edn` dependencies.
