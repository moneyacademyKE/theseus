# Blood-only Theseus: gap analysis against the measured surface

Written 2026-12-29 EAT from a live census at Theseus HEAD `f298bb6`. Owner goal:
move Theseus from a Babashka/Blood hybrid to a Blood-only codebase **without a
decrease in effectiveness**. This page says what that costs, what it buys, and where
the line actually is.

## Verdict

A wholesale port is not the goal the constraint permits. 120,906 lines of Clojure,
261 namespaces and 2,948 tests are the ratchet that makes agent work fast; rewriting
them removes the ratchet for months, which *is* the decrease in effectiveness you
ruled out. What the constraint does permit is a sharper goal: **the data plane goes
Blood, the control plane stays Clojure, and Babashka is demoted from host to
accelerator** until every fallback it provides is provably dead. That is a reachable,
measurable end state; blood-only-as-runtime is a research project with a four-gate
prerequisite list.

## First, the word Blood means three things on this box

| name | what it actually is | can it run Theseus code? |
|---|---|---|
| `blood` 0.0.28 | the real compiler/toolchain, `/Users/moe/.blood/bin/blood` -> `toolchains/v0.0.28` (default since 2026-12-30; `v0.0.23` kept on disk for rollback) | it compiles Blood to native; **no `repl` verb exists on either release** |
| `bloodunison` | a Unison-like functional runtime *written in* Blood: 72 modules, 35,156 LOC, 530/530 tests, 1,167,272-byte binary, ~22us per warm eval | **no** -- it evaluates prefix S-expressions in its own AST |
| `bloodbender` | `#!/bin/sh exec bb -cp src -m bloodbender.cli` | it *is* Babashka; the flagship Blood REPL advertised on Turn 0 runs on the JVM |

That third row is the finding worth reading twice. `bb blood:repl` is documented as
delegating to `bloodbender`. So the hybrid is not Clojure-plus-Blood in equal parts:
it is Clojure with native Blood *accelerators*, and the parts wearing the word Blood
split between one true compiler, one separate language, and one Babashka launcher.

## The census

| dimension | measured |
|---|---|
| Clojure source | 669 files, 120,906 LOC -- `src/` 64,543, `test/` 53,420 |
| namespaces | 261 |
| test files / `deftest` forms | 385 / 2,948 |
| `.blood` files inside the Theseus repo | **0** -- all Blood source lives in sibling repos |
| `.rs` files | 26, 449,743 LOC, **all under `ops/tg-userbot/target/**`** (cargo build artifacts, not source) |
| Java interop blast radius | 62 files: `java.io.File` 35, `Thread/` 25, `Atomic` 12, `RandomAccessFile` 7, `ProcessHandle` 7, `Executors` 4, `Socket` 2, `ProcessBuilder` 1, `ServerSocket` 1 |
| Maven deps / pods | `kbosompem/bb-excel` 0.1.1; pods `go-sqlite3` 0.3.13, `buddy` 0.3.4 |
| native Blood surface already shipped | 7 kernels (`blood-coords`, `-scan`, `-brain`, `-graph`, `-search`, `-lexer`, `-usage-stats`) + `bloodbankai` + `bloodunison` |
| fallback pattern | 20 `bb_agent/blood_*.clj` adapters; only **8** expose a `:no-fallback?` gate -- the net is uneven, not uniform |

Note the fallback column: the Babashka half is not incidental, it is a deliberate
safety net -- `if the binary is missing, do it in Clojure`. Any blood-only plan has
to decide whether it deletes that net or inherits it, and deleting it before the
native path is proven on every real input is how an agent loses its resilience.

The count says more than the pattern: 20 adapters, 8 gated. Twelve call a native binary
with no declared way to opt out of it, so "the hybrid always falls back" is not
currently true of the hybrid. Fixing that asymmetry is cheaper than any port and it is
measurable today.

## Gap classes, ranked by whether effort fixes them

1. **Feedback-loop gap -- fatal to a full port, and it is not a code gap.** Theseus
   is built REPL-first: `repl_eval` holds a live per-workspace nREPL session with
   sticky `*1 *2 *3 *e`, `in-ns`, `def`s and `add-tap` collectors. Blood's inner loop
   is edit-build-run. The moment probing an idea costs a compile instead of 0.04ms
   warm, the agent's iteration rate drops by orders of magnitude. Every other gap can
   be closed with labour; this one closes only when Blood ships a live-heap REPL, and
   0.0.28 has no `repl` verb to extend either (re-probed 2026-12-30: `blood repl` still answers `unknown command`), so this gap is a missing capability, not a version lag.
2. **Language-semantics gap -- fatal, needs redesign not translation.** No persistent
   maps or structural sharing, no keywords as identities, no `ex-data`, no
   multimethods/dispatch, no `binding`/dynamic scope, no reader/EDN, no atoms with
   watcher graphs. 261 namespaces encode behaviour *in* those idioms; a port is a
   rewrite of the domain model, not a syntax exercise.
3. **Interop gap -- mostly fixable, three hard spots.** `std.sys.Fs`, `std.sys.Process`
   and Blood channels/atomics cover `File`, `ProcessBuilder`, `ProcessHandle` and most
   of the concurrency surface. The genuinely hard ones: the nREPL server itself
   (`ServerSocket` + bencode -- exists only to serve Clojure code), `RandomAccessFile`
   append semantics behind session logging, and `clojure.lang.Atom` + watchers, which
   is a reactive pattern Blood has no analogue for.
4. **Dependency gap -- fixable at a correctness price.** sqlite via Blood FFI is
   plausible (declared C, `@ptr` slices). Crypto is not: bloodunison's own stdlib marks
   BLAKE3/TLS *unaudited, pre-1.0*, so replacing pod `buddy` means shipping unaudited
   crypto into a live agent that holds Telegram credentials. `bb-excel` has no Blood
   equivalent at all -- xlsx becomes hand-written OPC/zip/XML parsing.
5. **Evidence gap -- fixable, expensive, and it gates everything else.** The 2,948
   `deftest` forms are the commit-time ratchet the methodology depends on. `blood test`
   works well (530/530 in bloodunison proves the harness), but the *content* does not
   port: provider fakes, Telegram fixtures, session-log assertions must be re-derived.
   Until they are, every change is blind.
6. **Scale gap -- arithmetic, not opinion.** 120,906 LOC against bloodunison, the most
   mature Blood artifact on this machine, at 35,156 LOC. Better still: every line of
   Blood on this box -- seven kernels plus `bloodbankai` plus `bloodunison` -- totals
   64,579 LOC, which is almost exactly Theseus's own `src/` tree at 64,543. So the port
   is not a refactor, it is a doubling of the codebase before a single line retires. The
   seven existing kernels got ported because each is one narrow algorithm; that is the
   shape that pays, and an agent loop is not.

## The measurement that decides the economics

The case for native Blood rests on startup and per-eval latency. Both measured today:

The case for native Blood rests on startup and per-eval latency. Both measured
today on this machine.

| lane | measured | method |
|---|---|---|
| `bb -e` cold boot | ~20-30ms per process | 5 isolated runs |
| `bb` x 50 boots | 2s total = **~40ms per boot** | wall-clock loop |
| `bb` in-process eval | **27ns each** | 20,000 evals inside one boot |
| `bloodunison version` | 200 launches in **under 1s**; mean 7.6ms over 20 warm runs | wall-clock loop + README figure |
| `bloodunison repl --json` 500 forms | 0.011s wall, ~22us/eval | one batched process, NDJSON out |
| shipped `theseus` artifact | 79,701,010-byte Mach-O `arm64` | `file` plus magic bytes plus `__PAGEZERO` |
| runtime shape | persistent daemon, not per-turn boot | `com.theseus.telegram` pid 20836, `com.theseus.schedule-tick` |

Read the last two rows together, because they carry the argument. Theseus does not boot
`bb` per turn: it ships as one native binary held resident by launchd. The startup cost
Blood would save is therefore already paid once at daemon start, not per tool call, and
the remaining per-call cost is the provider round trip -- seconds, against 20ms of
interpreter and 22us of eval. The 1000x win on `bb blood:coords` (30ms versus 35s) is
real because it replaced a 35-second *computation*. Nothing in the agent loop is a
35-second computation. Native startup is not the bottleneck this migration would
relieve, and any plan justified by "native is faster" owes a number naming which
measured step it shortens.

What Blood does buy, on this evidence, is not speed. It is a zero-dependency artifact
(the seven kernels are 240-682 LOC and 230-320KB each; `bloodunison` is 1.17MB with no
runtime at all, against a 79.7MB Theseus binary that carries a JVM), content addressing
as a storage primitive rather than a convention, and an effect/evidence kernel --
`effects`, `evidence`, `trust`, `turnstile`, `sandbox_policy` -- that fits the Theseus
thesis better than a Clojure data map does. Those are correctness and footprint
arguments, and they survive measurement. The latency argument does not.

## Recommended end state: demote, do not delete

Target is not zero Clojure; it is zero *decisions* made in Clojure that a native path
already covers. Three moves, in order:

- **Instrument the fallbacks.** Add a hit counter per `blood_*.clj` fallback branch to
  the usage-stats kernel. Retires the Babashka half on evidence instead of
  enthusiasm -- and it is the only step here that is a day of work, not a quarter.
- **Move the data plane, keep the control plane.** Store, evidence, trust, ranking,
  lexing, path resolution: pure, narrow, already proven at 1000x, and Clojure-idiom
  light. bloodunison already implements a content-addressed store and a trust/turnstile
  kernel in Blood -- reuse that instead of rewriting Theseus's memory layer around it.
  Telegram intake, provider streaming, tool orchestration, the plan/task plane: keep in
  Clojure, where the live heap and the 2,948-test net earn their keep.
- **Put four gates in front of any control-plane port.** (i) Blood ships a real REPL
  with a live heap; (ii) persistent-map semantics exist or the data model is
  redesigned as content-addressed values; (iii) sqlite, crypto and xlsx have audited
  Blood equivalents; (iv) a ported subsystem arrives with its own test count printed
  next to the Clojure one it replaces. No gate is a weekend. Three are upstream.

## Not verified

- ~~Whether Theseus ships as a native-image binary or runs `bb` per turn~~ resolved:
  `/Users/moe/.local/bin/theseus` is a 79,701,010-byte Mach-O `arm64` executable run as
  a resident launchd job, so interpreter boot is not on the per-turn path at all. What
  was NOT measured is per-tool-call provider latency, which is the actual hot cost.
- The exact per-kernel fallback-hit rates (unknown until step one exists; the argument
  for step one is that nobody currently knows).
- `docs/ARCHITECTURE.md` module-count drift flagged in the bloodunison thread, still
  unchecked; and the `b`-for-any-type bug (`default_type_cache` types 7 names,
  sentinel `TypeVar(-1)` renders as an ordinary binder) is open in `bloodunison` and
  blocks any claim that a typed Blood REPL beats nREPL.