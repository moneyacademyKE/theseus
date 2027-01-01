# ADR 0352 — Wave 14 In-Process Blood `--cdylib` Fleet (27 Engines): `turn_guard` (`v2.164.0`)

- **Date:** 2027-01-01
- **Status:** Accepted & Shipped (`v2.164.0`)
- **Builds On:** ADR 0342–0351 (`v2.154.0`–`v2.163.0`)

## Context

`bb-agent.doom-loop/inert-class` classifies a pre-execution rejection into a coarse
shape (`:syntax`, `:script-shape`, `:sandbox`, `:codemode`, `:edit-shape`, `:argv`,
`:eval`, `:inert`) so that differently-worded rejections of the *same* mistake
accumulate one streak instead of hiding in fresh signatures. The streak key is
`<tool>:inert:<class>` and it drives the long inert fuse (nudge at 2, trip at 6).
The classifier ran as eight ordered `str/includes?` probes over a lower-cased copy of
the error message.

## Decision

Add **`libblood_turn_guard.dylib`** (`134,874` bytes,
`@budget(max_heap_allocs: 0)` zero-heap packed-`u64` class code,
`@export("blood_inert_class_code")`) in `/Users/moe/blood-turn-guard` — `main.blood`
at package root (`230` LOC) with nine inline `test` blocks — built with
`blood build --release --emit cdylib`, installed to
`~/.local/lib/libblood_turn_guard.dylib` (sha256 `bb0b641f…`), and wired into
`src/bb_agent/doom_loop.clj` via `src/bb_agent/blood_turn_guard.clj` (`93` LOC).

Codes mirror the reference probe order — 0 `:syntax`, 1 `:script-shape`,
2 `:sandbox`, 3 `:codemode`, 4 `:edit-shape`, 5 `:argv`, 6 `:eval`, 7 `:inert` —
and **code 63 is reserved as the scanner's own deferral signal**, absent from
`code->class` on purpose. The pure-Clojure body is preserved verbatim as
`inert-class-clj` (the reference implementation and the fallback); `inert-class`
tries native inside `try/catch` and falls back on the
`:bb-agent.blood-turn-guard/unavailable` sentinel.

**Two contract details the first red run forced, both now guarded by tests.**

1. **`0` is a live class code (`:syntax`), so an empty input may NOT shortcut to
   `0`.** The first draft did exactly that and mislabelled `""` as `:syntax` where
   the reference answers `:inert`. The scanner is now asked with length `0` and
   answers `:inert`.
2. **`::unavailable` is itself a keyword**, so `(if (keyword? native) native …)`
   handed the *sentinel* back as if it were a class. The dispatch now excludes it
   explicitly: `(and (keyword? native) (not= native unavailable))`.

**Non-ASCII defers rather than guesses.** `str/lower-case` folds Unicode
(`I couldn’t` → `i couldn’t`), while the ASCII-only scanner folds `A-Z` only, so
any byte ≥ 0x80 makes it return code 63 → `::unavailable` → the Clojure path. The
parity suite pins this: an em-dash message coincidentally agrees (`:inert` on both
sides) but is still classified by deferral, not by luck.

**Three needles are case-SENSITIVE in the reference** (`:script`, `requires :path`,
`sh-argv`) while the rest are matched against the lower-cased message. The scanner
reproduces that asymmetry exactly — `MISSING KEY :SCRIPT` is `:inert`, not
`:script-shape`. Group order also matters: `delimiter` beats `unable to resolve`,
so `"unable to resolve, but no delimiter problem"` is `:syntax`.

**No new dependency:** zero `bb.edn` additions — the 27th engine rides the existing
`babashka.ffi` + `blood` toolchain. Runtime symbols (`blood_thread_enter`,
`blood_thread_leave`, `blood_last_trap_code`) come from the plain cdylib build, as
the other 46 adapters already rely on.

## Measured Verification Receipts

- **Blood toolchain (`v0.0.28`):** `blood test` in `/Users/moe/blood-turn-guard` →
  **`9 passed, 0 failed`**; `blood build --release --emit cdylib` produced
  `libmain.dylib` (`134,874` bytes) → installed as
  `~/.local/lib/libblood_turn_guard.dylib` (sha256
  `bb0b641f09fb8c278e8a5e3e66aba3769cf97f582396499ecf8ef280330c70c1`), exporting
  `blood_inert_class_code`, `blood_thread_enter`, `blood_thread_leave`,
  `blood_last_trap_code`.
- **Focused suite:** `bb -e` `run-tests` on `bb-agent.blood-turn-guard-test` →
  `Ran 10 tests containing 175 assertions. 0 failures, 0 errors.` — a `39`-row corpus
  checked against the shipped reference, the wired entry point, and the native
  scanner; plus the deferral cases, the `""` guard, the fuse behaviour through
  `observe-results`, `resolve-lib` precedence, and the exhaustive code map.
- **Benchmark (500 calls, warm):** native `1072.8 µs` (`2.15 µs/call`) vs Clojure
  `283.5 µs` (`0.57 µs/call`) → **`0.26×` — the native path is ~3.8× SLOWER.**
- **clj-kondo / `bb lint`:** `errors: 0, warnings: 0` (`EXIT=0`).
- **Full suite, fresh process:** `Ran 2332 tests containing 16867 assertions.
  0 failures, 0 errors.` (was `2322` before this wave; the new namespace is
  registered in `unit_runner.clj` on both the `:require` and `run-tests` sides).

## Consequences

- Theseus reaches a **27-engine in-process native Blood `.dylib` fleet** with zero
  new `bb.edn` dependencies.
- **Honest performance note, and it goes against the fleet's own crossover rule:**
  the reference is eight `str/includes?` calls on a short string — it costs
  `0.57 µs`. The native call pays an FFI transition, a confined-arena allocation,
  a byte-array copy and two runtime thread calls, and lands at `2.15 µs`.
  `brain/knowledge/blood-vs-babashka-scripting.md` says a Blood replacement must
  clear the sub-millisecond crossover; on this seam it does not. The engine is
  parity-exact and the fallback is intact, so nothing regresses in correctness or
  in kind — but this engine buys **zero** latency, and shipping it as a "speedup"
  would be a lie. The honest reason it exists is fleet uniformity and the
  zero-heap guarantee, not throughput.
- The `u64` code space is pinned by a test (`class-code-map-is-exhaustive`), so a
  future class cannot be added on one side only.
- Verdicts stay identical: `observe-results` sees the same `:syntax` streak key it
  saw before, proven through the fuse test (nudge at 2, trip at 6).
