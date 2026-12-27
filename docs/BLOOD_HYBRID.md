# BLOOD_HYBRID — Babashka + Blood hybrid stack

**Shipped:** v2.91.0 → v2.93.0 (ADR 0293 / 0294 / 0295, all 2026-12-27).
**Shape:** Babashka is the brain, native Blood binaries are the muscle.

> Empirical reference. Every number below was measured on this machine against
> the real binaries; every public name was read out of the shipped source.
> Where the ADRs are cited but the ADR files are not yet in `docs/adr/`
> (the directory currently ends at `0290`), that is stated plainly.

---

## 1. Architecture — brain and muscle

```
        chat / CLI / tool call / Code Mode script
                        │
              ┌─────────┴──────────┐
              │   Babashka brain    │   JVM startup tax per invocation
              │  (theseus binary)   │   orchestration, parsing, receipts
              └─────────┬──────────┘
                        │  argv + cwd + env, bounded by a timeout
       ┌────────────────┼────────────────┐
       │                │                │
 ┌─────▼──────┐  ┌──────▼───────┐  ┌─────▼──────┐
 │ bloodbankai│  │ bloodunison  │  │   blood    │
 │ task store │  │ compiler     │  │  compiler  │
 │ (native)   │  │ bridge       │  │  (native)  │
 │ .bankai/   │  │              │  │            │
 │ tasks.bdb  │  │              │  │            │
 └────────────┘  └──────────────┘  └────────────┘
```

Three rules hold across every module:

1. **Adapters own their argv.** `tool/blood.clj` never rebuilds a command line —
   it delegates to the adapter that owns the wire shape. One definition per verb.
2. **A missing binary is a value, never an exception.** Absence comes back as
   `{:ok? false :error :binary-missing …}` (adapters) or a `common/error-result`
   with `:executed? false` (tools).
3. **Exit status alone is not a verdict.** `bloodunison lsp-diag` and `verify`
   both exit 0 on failure; the stdout text is the verdict. `blood_verify.clj`
   exists for exactly this reason.

### Native binaries and how to point at them

| Binary | Default path | Override env var | Default timeout |
|---|---|---|---|
| `bloodbankai` | `/Users/moe/.local/bin/bloodbankai` | `$BLOODBANKAI_BIN` | 15 000 ms |
| `bloodunison`  | `/Users/moe/.local/bin/bloodunison`  | `$BLOODUNISON_BIN`  | 15 000 ms |
| `blood`        | `/Users/moe/.blood/bin/blood`        | `$BLOOD_BIN`        | 60 000 ms |

Precedence is uniform: `opts :bin` > env var > default path. `blood_bench.clj`
resolves differently — a value containing `/` is used verbatim, a bare name is
looked up on `PATH`.

The `bloodbankai` store keys off the working directory
(`<cwd>/.bankai/tasks.bdb`); `init!` is what creates the `.bankai` directory.

---

## 2. Module table

Ten source modules, ten test suites. Names are exact public API, read from
source.

### Adapters (native bridge)

| Module | Namespace | Public API (selected) |
|---|---|---|
| `src/bb_agent/blood_bankai.clj` | `bb-agent.blood-bankai` | `resolve-bin`, `available?`, `parse-output`, `run-cmd!`, `init!`, `create!`, `list-tasks`, `ready`, `show`, `prime`, `pipeline`, `formula-presets`, `snapshot!`, `branch-list`; argv builders `create-args`, `list-args`, `ready-args` |
| `src/bb_agent/blood_unison.clj` | `bb-agent.blood-unison` | `resolve-bin`, `available?`, `run-cmd!`, `version`, `eval-expr`, `type-expr`, `hash-expr`, `format-expr`, `lsp-diag`, `verify`, `metrics`, `out-trim`; argv builders `version-args`, `eval-args`, `type-args`, `hash-args`, `format-args`, `lsp-diag-args`, `verify-args`, `metrics-args` |
| `src/bb_agent/blood_repl.clj` | `bb-agent.blood-repl` | `new-session`, `add-def`, `reset-session`, `list-defs`, `set-engine`, `definition?`, `render-package`, `render-snippet`, `blood-args`, `eval!`, `handle-command!`, `help-text` |
| `src/bb_agent/blood_verify.clj` | `bb-agent.blood-verify` | `parse-diag-lines`, `content-hash`, `lsp-check-file!`, `verify-snippet!` |

### Diagnostics

| Module | Namespace | Public API |
|---|---|---|
| `src/bb_agent/blood_doctor.clj` | `bb-agent.blood-doctor` | `measure-call`, `check-binary!`, `default-probes`, `doctor!`, `format-report`, `bankai-identity-args`, `missing-detail` |
| `src/bb_agent/blood_bench.clj` | `bb-agent.blood-bench` | `summarize`, `sample-call`, `resolve-bin`, `available?`, `bench-binary!`, `compare-hybrid!`, `format-comparison`, `default-plan` |

### Surfaces

| Module | Namespace | Public API |
|---|---|---|
| `src/bb_agent/blood_chat.clj` | `bb-agent.blood-chat` | `parse-command`, `usage-text`, `handle-command!` |
| `src/bb_agent/blood_codemode.clj` | `bb-agent.blood-codemode` | `bbk-prime`, `bbk-ready`, `bbk-create!`, `bbk-presets`, `bu-eval`, `bu-type`, `bu-hash`, `bu-lsp`, `bu-verify`, `brepl-eval!`, `doctor!`, `helpers-doc`, `bindings-map` |
| `src/bb_agent/tool/blood.clj` | `bb-agent.tool.blood` | `run-blood-bankai-tool`, `run-blood-unison-tool`, `handlers`, `bankai-actions`, `unison-actions` |
| `src/bb_agent/tool/blood_schema.clj` | `bb-agent.tool.blood-schema` | `definitions`, `tool-names`, `validate-args` |

### Test suites

| Suite namespace | Test file | Tests / assertions (as shipped) |
|---|---|---|
| `bb-agent.blood-bankai-test` | `test/bb_agent/blood_bankai_test.clj` | 9 / 87 |
| `bb-agent.blood-unison-test` | `test/bb_agent/blood_unison_test.clj` | 6 / 80 |
| `bb-agent.tool-blood-test` | `test/bb_agent/tool_blood_test.clj` | 10 / 203 |
| `bb-agent.blood-repl-test` | `test/bb_agent/blood_repl_test.clj` | 21 / 102 |
| `bb-agent.blood-doctor-test` | `test/bb_agent/blood_doctor_test.clj` | 28 / 120 |
| `bb-agent.blood-verify-test` | `test/bb_agent/blood_verify_test.clj` | 8 / 64 |
| `bb-agent.tool-blood-schema-test` | `test/bb_agent/tool_blood_schema_test.clj` | 11 / 205 |
| `bb-agent.blood-chat-test` | `test/bb_agent/blood_chat_test.clj` | 26 / 68 |
| `bb-agent.blood-bench-test` | `test/bb_agent/blood_bench_test.clj` | 17 / 65 |
| `bb-agent.blood-codemode-test` | `test/bb_agent/blood_codemode_test.clj` | 9 / 70 |

Each release cut also carried `bb certify` → 100/100 (Grade A+), all six gates
PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`,
`test-roster`).

---

## 3. Measured cold-startup benchmarks

`bb blood:bench` times n cold invocations of the hybrid trio and reports
`speedup = theseus p50 / row p50`. `theseus` is Babashka-hosted and pays the
JVM startup tax; the two native binaries do not.

**Live measurement, n = 5** (v2.93.0):

| Binary | p50 | speedup vs theseus |
|---|---|---|
| `theseus` (`--version`) | **31.97 ms** | 1.00× |
| `bloodbankai` (`help`) | **5.26 ms** | **6.08×** |
| `bloodunison` (`version`) | **3.46 ms** | **9.24×** |

Single-call latencies measured by `blood_doctor.clj` on the live binaries
(v2.92.0): `bloodunison version` **3.42 ms**, `bloodbankai presets`
**5.15 ms**, `bloodbankai help` **6.15 ms**.

Reading the numbers: native Blood starts ~6–9× faster than the Babashka brain,
so the hybrid pays the JVM tax only when the *brain* runs. That is the whole
argument for keeping heavy work in the muscle and orchestration in the brain.

Reproduce:

```bash
bb blood:bench          # n defaults to 5
bb blood:bench 20       # more samples
bb blood:doctor         # per-binary health + one-shot latency
```

---

## 4. `/blood` chat surface and CLI usage

### Chat (Telegram / CLI router)

`bb-agent.blood-chat/handle-command!` takes one line and returns **a string,
always** — a missing binary, an unknown subcommand, and a delegate that throws
all come back as prose, never a stack trace. An empty string means the line was
not a `/blood` command at all.

```
/blood doctor             health + latency report for the Blood toolchain
/blood bankai <args...>   run the bloodbankai task-store binary
/blood unison <args...>   run the bloodunison compiler bridge
/blood repl <expr>        evaluate a Blood expression; the session persists
/blood help               show this message
```

The prefix is `@bot`-tolerant (`/blood@somebot doctor` parses the same).
`repl` keeps its raw remainder — `assert triple(4) == 12` is one expression,
not three tokens — while `bankai`/`unison` args split on whitespace, because
those are argv.

Examples:

```
/blood doctor
/blood bankai list --human
/blood unison version
/blood repl assert triple(4) == 12
```

### Tool surface (provider-facing)

Two tools registered in `src/bb_agent/tool.clj`; schemas and pure validation
live in `bb-agent.tool.blood-schema`.

- `blood_bankai` actions: `prime`, `list`, `ready`, `show`, `create`,
  `pipeline`, `formula-presets`, `snapshot`, `branch-list`
- `blood_unison` actions: `version`, `eval`, `type`, `hash`, `format`,
  `lsp-diag`, `verify`, `metrics`

The action enums in the advertised schema are **read from the dispatcher**, not
restated, so a new action cannot appear on one side only. `validate-args` is a
pure pre-flight: it answers "would the dispatcher reject this?" and never
touches the filesystem or runs a binary.

### CLI tasks (`bb.edn`)

```bash
bb blood:doctor
bb blood:bench [n-samples]
bb blood:repl "assert 1u64 == 1u64"
bb blood:repl            # reads REPL lines from stdin, session persists
```

`bb blood:repl` exits 1 when the evaluation is not `:ok?`.

---

## 5. Option A — the `blood-repl` (file-and-run) engine

Option A means **no line protocol and no hidden process**: each evaluation
renders a self-contained Blood test block into a throwaway package directory,
runs `blood test --engine <vm|native>`, and deletes the directory. The value
channel is the test verdict.

### Session API (pure state, no binary needed)

```clojure
(require '[bb-agent.blood-repl :as repl])

(def s (repl/new-session {}))          ; {:engine :vm :defs []}
(repl/set-engine s :native)             ; :vm | :native — anything else throws
(repl/add-def s "pub fn triple(n: i64) -> i64 { n * 3 }")
(repl/list-defs s)                      ; accumulated definitions, oldest first
(repl/reset-session s)                  ; clears defs, keeps the engine
```

`definition?` classifies a form as a top-level item (`fn`, `struct`, `enum`,
`const`, `type`, `extern`, `trait`, `impl`, optionally `pub`/`priv`/`@derive`-
prefixed). Items go in the package item section; everything else lands in the
test body.

### Evaluating

```clojure
(repl/eval! s "assert triple(4) == 12")
;; {:ok? true :session <s> :out "..." :err "" :engine :vm}
```

- A **successful definition-shaped** expression joins the session
  (`:session` comes back with the def appended). A failed eval leaves the
  session exactly as it was passed in.
- `render-snippet` supports `opts :provide` — `:host` → `std.sys.Host`,
  `:memfs` → `std.sys.MemFs`, or raw strings — wrapping the body in
  `provide { … } { … }`. Both engines accept host/memfs effects.
- `opts :test-name` renames the generated test.
- `opts :db` points the run at a specific store directory.

### Two measured quirks that will bite you

1. **A bare expression statement is rejected by the type checker** — `dbg(1 + 1)`
   fails with "expected `()`, found value". Write an assertion
   (`assert triple(4) == 12`) or a statement block. The fallback body used for a
   definition-only expression is the *typed* `assert 1u64 == 1u64`; a bare
   `assert 1 == 1` is rejected with `untyped_literal` when a definition is in
   scope.
2. **`--show-output` is deliberately never passed.** The VM engine refuses it:
   `--engine vm cannot capture output; host effects require native execution`.

### Command surface

`handle-command!` dispatches one REPL line. A leading `:` or `/` selects a
local command; anything else is evaluated.

| Command | Effect |
|---|---|
| `:help` | show the command list |
| `:defs` | list accumulated definitions, numbered |
| `:reset` | clear accumulated definitions |
| `:vm` | evaluate with the Blood VM engine |
| `:native` | evaluate with the native engine |

Anything else → `{:command :eval, …}`. An unknown `:` command returns
`{:ok? false :command :unknown-command :error :unknown-command}` plus the help
text; the original session is untouched.

---

## 6. Code Mode — `bindings-map` quick reference

`bb-agent.blood-codemode` gives workflow scripts short verbs instead of
adapter-qualified names. Every helper delegates to exactly one underlying
adapter call and hands back that call's receipt unchanged.

`bindings-map` returns a **symbol → fn** map that a SCI / `run_workflow` script
can splice into its environment. Each value is a thin lambda over its helper
var resolved *at call time*, so a redefined helper — or a redefined adapter
underneath it — still takes effect in a script that captured the map earlier.

| Symbol | One-liner | Delegates to |
|---|---|---|
| `bbk-prime` | Read the bloodbankai briefing — the store's one-screen primer. | `blood-bankai/prime` |
| `bbk-ready` | List the tasks an agent may start now, in policy order. | `blood-bankai/ready` |
| `bbk-create!` | File a new task in the bloodbankai store. | `blood-bankai/create!` |
| `bbk-presets` | List the built-in formula preset names. | `blood-bankai/formula-presets` |
| `bu-eval` | Evaluate one expression with bloodunison. | `blood-unison/eval-expr` |
| `bu-type` | Report the inferred type of one expression. | `blood-unison/type-expr` |
| `bu-hash` | Content hash of one expression. | `blood-verify/content-hash` |
| `bu-lsp` | LSP diagnostics for one file, parsed. | `blood-verify/lsp-check-file!` |
| `bu-verify` | Verify one named snippet inside source. | `blood-verify/verify-snippet!` |
| `brepl-eval!` | Evaluate a Blood expression in a REPL session. | `blood-repl/eval!` |
| `doctor!` | Health and latency report for the Blood toolchain. | `blood-doctor/doctor!` |
| `helpers-doc` | This description of every helper. | — |

`helpers-doc` and `bindings-map` both read from one private `helper-entries`
list, so the two cannot drift apart.

Notes:

- `brepl-eval!` is the only stateful helper. It hands the session back inside
  its receipt: `(brepl-eval! expr)` starts fresh, `(brepl-eval! session expr)`
  continues one.
- `bbk-create!` takes one map carrying both task fields (`:title`
  `:description` `:priority` `:kind` `:parent` `:labels`) and run opts
  (`:bin` `:timeout` `:cwd` `:extra-env`).
- `bu-hash` returns `{:ok? bool :hash str-or-nil :err str}`; `bu-verify`
  returns `{:ok? bool :name str :out str :err str}`; `bu-lsp` returns the raw
  receipt plus `:diagnostics` (vector of `{:line :col :message :raw}`) and
  `:clean?`.

Example splice:

```clojure
(def bm (bb-agent.blood-codemode/bindings-map))
;; in a workflow script environment:
((:bbk-ready bm))
((:bu-eval bm) "1 + 1")
```

---

## 7. Zero-dep graceful degradation contract

**Zero new dependencies.** The whole layer rides on `babashka.process`,
`babashka.fs`, `cheshire.core`, `clojure.string`, `clojure.walk` — all already
in `bb.edn`. No npm, no pip, no MCP server, no sidecar process.

**The contract: absence degrades to a value, never an exception, and the
degraded state is distinguishable from a working one.**

| Seam | Missing-binary shape | Notes |
|---|---|---|
| `blood-bankai/run-cmd!` | `{:ok? false :exit 127 :error :binary-missing :out "" :err "binary not found: <bin>" :bin <path>}` | `available?` checks exists + isFile + canExecute |
| `blood-unison/run-cmd!` | `{:ok? false :error :binary-missing :exit nil :out "" :err "" :bin <path>}` | |
| `blood-repl/eval!` | `{:ok? false :error :binary-missing :session <unchanged> :engine <engine> :out "" :err "blood binary not found: <bin>"}` | session is never mutated by a failed eval |
| `blood-doctor/check-binary!` | row `{:status :missing :ok? false :latency-ms nil :detail <install hint>}` | the probe never runs when the binary is absent, so latency is `nil`, not `0` |
| `blood-doctor/doctor!` | report with `:missing` count > 0 | never throws for an absent or misbehaving binary; a probe that throws is a `:fail` row — "a doctor that dies on the patient cannot finish the report" |
| `tool/blood.clj` handlers | `common/error-result` with `:executed? false :error :binary-missing` | plus the install hint naming `$BLOODBANKAI_BIN`/`$BLOODUNISON_BIN` |
| `tool/blood-schema/validate-args` | `{:ok? false :error "..."}` | pure; never runs a binary |
| `blood-codemode` helpers | `{:ok? false :error :exception :err "<message>"}` | `safely` wraps every helper — no adapter throw escapes into a workflow script |
| `blood-chat/handle-command!` | prose: `"<binary> binary not found at <bin>. Install it, or point the environment at it."` | |
| `blood-verify/content-hash` | `{:ok? false :hash nil :err "bloodunison binary not available (<bin>)"}` | `:err` is `""` only on success |
| `blood-verify/lsp-check-file!` | receipt with `:diagnostics [] :clean? false` | stderr is folded into `:diagnostics` only when the binary actually ran, so "missing binary" stays distinguishable from "sick file" |

Timeouts are equally graceful: `:timeout? true` with `:exit 124` on the
`bloodbankai` adapter, `:error :timeout` on `bloodunison` and `blood-repl`. A
hung process is destroyed (`p/destroy-tree`) rather than leaked.

---

## Appendix — ADR map

| Release | ADR | What it added |
|---|---|---|
| v2.91.0 | ADR 0293 | `blood_bankai` + `blood_unison` adapters |
| v2.92.0 | ADR 0294 | Full hybrid layer: `tool/blood.clj`, `blood_repl.clj` (Option A), `blood_doctor.clj`, `blood_verify.clj` |
| v2.93.0 | ADR 0295 | `tool/blood_schema.clj`, `blood_chat.clj` (`/blood` router), `blood_bench.clj` (latency harness), `blood_codemode.clj` (Code Mode helpers) |
| v2.94.0 | ADR 0296 | End-to-end hybrid wiring (`discover_tools`, `bb blood:*`, Telegram `/blood`, `docs/BLOOD_HYBRID.md`) |
| v2.95.0 | ADR 0297 | Wave 6: ADRs `0293`–`0296`, `blood_bankai_sync.clj`, `blood_repl_history.clj`, `blood_hybrid_e2e_test.clj` |

All ADR files `0293`–`0297` live under `docs/adr/`.
