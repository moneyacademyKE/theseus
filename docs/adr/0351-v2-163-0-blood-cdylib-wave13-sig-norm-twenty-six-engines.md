# ADR 0351 — Wave 13 In-Process Blood `--cdylib` Fleet (26 Engines, Zero New Dependencies): `sig_norm` (`v2.163.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.163.0`)
- **Builds On:** ADR 0342–0350 (`v2.154.0`–`v2.162.0`)

## Context

`bb-agent.action-receipts/claimed-actions` masks what a reply claims to have done —
`:send` (sent/emailed/messaged/posted/notified/uploaded) and `:file`
(wrote/written/saved/edited/downloaded/created/updated/deleted) — so an unbacked claim
can be detected. It ran as a pure-Clojure regex pass: fenced-block strip
(`#"(?s)```.*?```"`), sentence split (`#"(?<=[.!?\n])\s+"`), a negation-prefix skip,
and two case-insensitive claim patterns. Every assistant reply paid that cost.

## Decision

Add **`libblood_sig_norm.dylib`** (`118,378` bytes, `@budget(max_heap_allocs: 0)`
zero-heap packed-`u64` bitmask, `@export("blood_claimed_actions_mask")`) in
`/Users/moe/blood-sig-norm` — `main.blood` at package root (`282` LOC) with eight
inline `test` blocks — built with `blood build --release --emit cdylib`, installed to
`~/.local/lib/libblood_sig_norm.dylib`, and wired into
`src/bb_agent/action_receipts.clj` via `src/bb_agent/blood_sig_norm.clj` (`93` LOC).

The engine reproduces each reference regex as an explicit allocation-free byte
scanner with Java-compatible `\w` boundaries: fence strip, sentence split on
whitespace after `[.!?\n]`, negated-prefix skip, and the two claim patterns. Bit 0
is `:send`, bit 1 is `:file`. The pure-Clojure body is preserved verbatim as
`claimed-actions-clj`; `claimed-actions` tries native inside `try/catch` and falls
back to it whenever the dylib is missing or throws
(`:bb-agent.blood-sig-norm/unavailable` sentinel).

**One deliberate contract change.** Claim kinds are canonicalised to
`claim-patterns` order (`[:send :file]`) rather than first-seen sentence order. A
`u64` bitmask structurally cannot record which sentence a claim came from, so the
ordering had to be pinned or the native and Clojure paths would diverge on
multi-sentence replies. `unbacked-claims` tests set membership only, so no caller
observes the change.

**No new dependency:** zero `bb.edn` additions — the 26th engine rides the existing
`babashka.ffi` + `blood` toolchain. Runtime symbols (`blood_thread_enter`,
`blood_thread_leave`, `blood_last_trap_code`) come from the plain cdylib build, as
the other 46 adapters already rely on.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood test` in `/Users/moe/blood-sig-norm` →
  **`8 passed, 0 failed`**; `blood build --release --emit cdylib` produced
  `libblood_sig_norm.dylib` (`118,378` bytes, sha256 `2f41c84d…`), exporting
  `blood_claimed_actions_mask`, `blood_thread_enter`, `blood_thread_leave`,
  `blood_last_trap_code`.
- **Focused suite:** `bb -e` `run-tests` on `bb-agent.blood-sig-norm-test` →
  `Ran 6 tests containing 179 assertions. 0 failures, 0 errors.` — `40` corpus rows
  checked three ways (Clojure reference, native mask, wired entry point), including
  negation, fence, and word-boundary traps, plus `resolve-lib` precedence and the
  unavailable-sentinel shape.
- **Benchmark (500 calls, warm):** native `1515.5 µs` (`3.03 µs/call`) vs Clojure
  `6419.3 µs` (`12.84 µs/call`) → **`4.24×` speedup**.
- **clj-kondo / `bb lint`:** `errors: 0, warnings: 0` (`EXIT=0`).
- **Full suite, fresh process:** `Ran 2322 tests containing 16692 assertions.
  0 failures, 0 errors.` (was `2313` before this wave; the new namespace is
  registered in `unit_runner.clj` on both the `:require` and `run-tests` sides).

## Commits

| SHA | What |
|---|---|
| `e2439710` | `feat(blood)` — `main.blood`, adapter, tests, roster registration |
| `428c5405` | `feat(receipts)` — `claimed-actions` runs the native mask, fallback intact |
| `1f0314ee` | `beads: bd-4d03 edit-status done` |

## Consequences

- Theseus reaches a **26-engine in-process native Blood `.dylib` fleet** with zero
  new `bb.edn` dependencies.
- Claim masking now costs one zero-heap FFI call per reply instead of a regex pass,
  with the Clojure path still reachable whenever the library is absent.
- Behaviour is pinned to a canonical kind order (`[:send :file]`), a change the
  bitmask forced and the parity suite now guards.
