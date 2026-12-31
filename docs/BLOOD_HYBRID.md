# BLOOD_HYBRID — Babashka + Blood hybrid stack

**Shipped:** v2.91.0 → v2.106.0 (ADR 0293 – ADR 0308; 0293–0299 on 2026-12-27,
0300–0306 on 2026-12-28, 0307–0308 on 2026-12-28).
**Shape:** Babashka is the brain, native Blood binaries are the muscle.

> Empirical reference. Every number below was measured on this machine against
> the real binaries; every public name was read out of the shipped source.
> ADR files `0293`–`0308` live under `docs/adr/`.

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
| `blood-session-scan` | `/Users/moe/.local/bin/blood-session-scan` | `$BLOOD_SESSION_SCAN_BIN` | 15 000 ms |
| `blood-brain-search` | `/Users/moe/.local/bin/blood-brain-search` | `$BLOOD_BRAIN_SEARCH_BIN` | 15 000 ms |

Precedence is uniform: `opts :bin` > env var > default path. `blood_bench.clj`
resolves differently — a value containing `/` is used verbatim, a bare name is
looked up on `PATH`. `blood_session_scan.clj` follows the uniform triple
(`resolve-bin`), and unlike the other three it has a **fallback**: an absent
binary degrades to a pure-Babashka scan of the same markers instead of failing
(§10). `blood_brain_search.clj` (Wave 14) follows the same uniform triple
(`resolve-bin`, `$BLOOD_BRAIN_SEARCH_BIN`, the `~/.local/bin` default) and
also carries a fallback — an absent kernel degrades to a pure-Babashka ranked
scan of the same corpus instead of failing (§14).

The `bloodbankai` store keys off the working directory
(`<cwd>/.bankai/tasks.bdb`); `init!` is what creates the `.bankai` directory.

---

## 2. Module table

Sixteen Blood source modules (Wave 15 added none), and the thirty-seven Blood
suites listed below. Names are exact public API, read from source. (Suite
counts are as shipped; the four Wave 12 scan suites, the Wave 13
`tool_blood_scan_test`, the two Wave 14 suites and the four Wave 15 suites were
measured on this machine.)

### Adapters (native bridge)

| Module | Namespace | Public API (selected) |
|---|---|---|
| `src/bb_agent/blood_bankai.clj` | `bb-agent.blood-bankai` | `resolve-bin`, `available?`, `parse-output`, `run-cmd!`, `init!`, `create!`, `list-tasks`, `ready`, `show`, `prime`, `pipeline`, `formula-presets`, `snapshot!`, `branch-list`; argv builders `create-args`, `list-args`, `ready-args` |
| `src/bb_agent/blood_unison.clj` | `bb-agent.blood-unison` | `resolve-bin`, `available?`, `run-cmd!`, `version`, `eval-expr`, `type-expr`, `hash-expr`, `format-expr`, `lsp-diag`, `verify`, `metrics`, `out-trim`; argv builders `version-args`, `eval-args`, `type-args`, `hash-args`, `format-args`, `lsp-diag-args`, `verify-args`, `metrics-args` |
| `src/bb_agent/blood_repl.clj` | `bb-agent.blood-repl` | `new-session`, `add-def`, `reset-session`, `list-defs`, `set-engine`, `definition?`, `render-package`, `render-snippet`, `blood-args`, `eval!`, `handle-command!`, `help-text` |
| `src/bb_agent/blood_verify.clj` | `bb-agent.blood-verify` | `parse-diag-lines`, `content-hash`, `lsp-check-file!`, `verify-snippet!` |
| `src/bb_agent/blood_brain_search.clj` | `bb-agent.blood-brain-search` | `resolve-bin`, `available?`, `search!`, `format-results`; `bin-env-var`, `default-timeout-ms`, `default-bin` |

### Sync and persistence

| Module | Namespace | Public API (selected) |
|---|---|---|
| `src/bb_agent/blood_bankai_sync.clj` | `bb-agent.blood-bankai-sync` | `bead->bankai-spec`, `plan-sync`, `sync!`, `normalize-title`, `bead-label`, `priority->number`, `canonical-status`; `label-prefix` |
| `src/bb_agent/blood_repl_history.clj` | `bb-agent.blood-repl-history` | `push-history`, `load-history`, `append-history!`, `save-session!`, `load-session`; `default-max-history` |
| `src/bb_agent/blood_sync_cli.clj` | `bb-agent.blood-sync-cli` | `parse-args`, `load-beads-readonly`, `run-sync`, `format-result`, `-main`; `usage` |

### Diagnostics

| Module | Namespace | Public API |
|---|---|---|
| `src/bb_agent/blood_doctor.clj` | `bb-agent.blood-doctor` | `measure-call`, `check-binary!`, `default-probes`, `doctor!`, `format-report`, `bankai-identity-args`, `missing-detail`; baseline seam `baseline-status`, `resolve-baseline-path`, `default-baseline-path`, `baseline-env-var`, `baseline-relative-path`; opt-in `:include-scan?` scan probe and `:include-brain?` brain-search probe, each appended only when asked |
| `src/bb_agent/blood_bench.clj` | `bb-agent.blood-bench` | `summarize`, `sample-call`, `resolve-bin`, `available?`, `bench-binary!`, `compare-hybrid!`, `format-comparison`, `default-plan`; `bench-session-scan!`, `bench-session-scan-bin`, `default-scan-args`, opt-in `:include-scan?` fourth row; `bench-brain-search!`, `bench-brain-search-bin`, `default-brain-args`, opt-in `:include-brain?` extra row |
| `src/bb_agent/blood_health_watch.clj` | `bb-agent.blood-health-watch` | `compare-reports`, `save-baseline!`, `load-baseline`, `check!`, `format-alerts`; `default-regression-pct`; the single baseline-path seam `resolve-baseline-path`, `default-baseline-path`, `baseline-env-var`, `baseline-relative-path` |
| `src/bb_agent/blood_session_scan.clj` | `bb-agent.blood-session-scan` | `resolve-bin`, `available?`, `scan-text-fallback`, `scan!`, `format-summary`; `bin-env-var`, `default-timeout-ms`, `default-bin` |

### Surfaces

| Module | Namespace | Public API |
|---|---|---|
| `src/bb_agent/blood_chat.clj` | `bb-agent.blood-chat` | `parse-command`, `usage-text`, `handle-command!` |
| `src/bb_agent/blood_codemode.clj` | `bb-agent.blood-codemode` | `bbk-prime`, `bbk-ready`, `bbk-create!`, `bbk-presets`, `bbk-sync-plan`, `bbk-sync!`, `bu-eval`, `bu-type`, `bu-hash`, `bu-lsp`, `bu-verify`, `brepl-eval!`, `doctor!`, `watch!`, `scan-sessions!`, `search-brain!`, `helpers-doc`, `bindings-map` |
| `src/bb_agent/tool/blood.clj` | `bb-agent.tool.blood` | `run-blood-bankai-tool`, `run-blood-unison-tool`, `run-blood-brain-search-tool`, `handlers`, `bankai-actions`, `unison-actions`, `brain-search-handlers`, `default-brain-dir` |
| `src/bb_agent/tool/blood_schema.clj` | `bb-agent.tool.blood-schema` | `definitions`, `tool-names`, `validate-args`, `brain-search-definition`, `brain-search-tool-name` |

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
| `bb-agent.blood-codemode-test` | `test/bb_agent/blood_codemode_test.clj` | 9 / 79 |
| `bb-agent.blood-bankai-sync-test` | `test/bb_agent/blood_bankai_sync_test.clj` | 22 / 112 |
| `bb-agent.blood-repl-history-test` | `test/bb_agent/blood_repl_history_test.clj` | 31 / 68 |
| `bb-agent.blood-sync-cli-test` | `test/bb_agent/blood_sync_cli_test.clj` | 37 / 104 |
| `bb-agent.blood-health-watch-test` | `test/bb_agent/blood_health_watch_test.clj` | 32 / 132 |
| `bb-agent.blood-hybrid-e2e-test` | `test/bb_agent/blood_hybrid_e2e_test.clj` | 17 / 236 |
| `bb-agent.blood-chat-sync-test` | `test/bb_agent/blood_chat_sync_test.clj` | 10 / 38 |
| `bb-agent.blood-codemode-sync-test` | `test/bb_agent/blood_codemode_sync_test.clj` | 10 / 44 |
| `bb-agent.blood-repl-cli-test` | `test/bb_agent/blood_repl_cli_test.clj` | 10 / 32 |
| `bb-agent.blood-chat-watch-test` | `test/bb_agent/blood_chat_watch_test.clj` | 13 / 37 |
| `bb-agent.blood-codemode-watch-test` | `test/bb_agent/blood_codemode_watch_test.clj` | 7 / 32 |
| `bb-agent.blood-tasks-wire-test` | `test/bb_agent/blood_tasks_wire_test.clj` | 13 / 39 |
| `bb-agent.blood-telegram-wiring-test` | `test/bb_agent/blood_telegram_wiring_test.clj` | 7 / 29 |
| `bb-agent.blood-session-scan-test` | `test/bb_agent/blood_session_scan_test.clj` | 4 / 23 |
| `bb-agent.blood-doctor-baseline-test` | `test/bb_agent/blood_doctor_baseline_test.clj` | 22 / 95 |
| `bb-agent.blood-chat-repl-cmd-test` | `test/bb_agent/blood_chat_repl_cmd_test.clj` | 7 / 65 |
| `bb-agent.blood-watch-live-test` | `test/bb_agent/blood_watch_live_test.clj` | 3 / 24 |
| `bb-agent.blood-sync-live-test` | `test/bb_agent/blood_sync_live_test.clj` | 6 / 19 |
| `bb-agent.blood-chat-scan-test` | `test/bb_agent/blood_chat_scan_test.clj` | 13 / 29 |
| `bb-agent.blood-codemode-scan-test` | `test/bb_agent/blood_codemode_scan_test.clj` | 7 / 31 |
| `bb-agent.blood-doctor-scan-test` | `test/bb_agent/blood_doctor_scan_test.clj` | 4 / 12 |
| `bb-agent.blood-bench-scan-test` | `test/bb_agent/blood_bench_scan_test.clj` | 19 / 54 |
| `bb-agent.blood-brain-search-test` | `test/bb_agent/blood_brain_search_test.clj` | 4 / 18 |
| `bb-agent.blood-scan-tool-wiring-test` | `test/bb_agent/blood_scan_tool_wiring_test.clj` | 8 / 34 |
| `bb-agent.blood-chat-brain-test` | `test/bb_agent/blood_chat_brain_test.clj` | see the §15 group receipt |
| `bb-agent.blood-codemode-brain-test` | `test/bb_agent/blood_codemode_brain_test.clj` | see the §15 group receipt |
| `bb-agent.tool-blood-brain-test` | `test/bb_agent/tool_blood_brain_test.clj` | see the §15 group receipt |
| `bb-agent.blood-brain-ops-test` | `test/bb_agent/blood_brain_ops_test.clj` | see the §15 group receipt |

All twenty-three Wave 1–8 suites were run together on this machine: **360 tests, 1 993
assertions, 0 failures, 0 errors.** (That total is the v2.97.0 receipt; the
Wave 9–12 rows added above were each receipted on their own runs — see the
ADR map — and are not re-summed into one figure here.) The Wave 12 receipt is
**162 tests, 794 assertions, 0 failures, 0 errors** across the ten Wave 12 and
E2E namespaces (ADR 0304). `bb-agent.blood-hybrid-e2e-test` is the
cross-module suite — it exercises the wiring end to end (schema ↔ dispatcher ↔
chat ↔ Code Mode ↔ CLI) rather than one namespace in isolation.

**Every Blood suite in that table except the two live-binary ones is named by
`test/bb_agent/unit_runner.clj`**, so `bb test:bb-agent` actually runs them
instead of leaving them green only on demand. `blood-sync-live-test` and
`blood-watch-live-test` are on disk but deliberately unrostered — they shell
out to the real binaries — and `bb test-roster` lists them under NEVER-RUN,
which is exactly what that report is for. `bb test-roster` is the machine that
proves it: a static read of
`bb.edn` and the runner files reports the named/required suite counts, ghosts,
unparsed and run-but-not-required calls. The three Wave 8 suites
(`blood-chat-watch-test`, `blood-codemode-watch-test`, `blood-tasks-wire-test`)
joined the roster in v2.98.0 (ADR 0300, `329` named / `329` required), the five
v2.100.0 fix-swarm suites joined in v2.101.0 (ADR 0303), and the roster then
read **`334` named / `334` required, `0` ghosts, `0` unparsed**.

The four Wave 12 scan suites joined the roster in v2.102.0 (ADR 0304) —
`blood-chat-scan-test`, `blood-codemode-scan-test`, `blood-doctor-scan-test`
and `blood-bench-scan-test` — alongside `blood-session-scan-test`,
`cli-agent-isolate-test`, `blood-chat-repl-cmd-test` and
`blood-doctor-baseline-test`, and the roster then read **`338` named /
`338` required, `0` ghosts, `0` unparsed`.**

The Wave 13 registration (ADR 0305) put the four Wave 12 unit suites into
`test/bb_agent/unit_runner.clj`, and the roster then read **`342` named /
`342` required, `0` ghosts, `0` unparsed`** — the Wave 12 suites had landed on
disk in v2.102.0 but only joined the machine-run set here. The roster grows;
the shape does not.

Wave 14 (ADR 0306) registered the four remaining Wave 13 unit suites and the
roster then read **`346` named / `346` required, `0` ghosts, `0` unparsed`.
It also shipped three suites of its own — `blood-brain-search-test`,
`blood-scan-tool-wiring-test` and the self-heal wiring suite
`self-heal-ephemeral-test` (§14).

**Wave 15 (ADR 0307) closed the roster: `359` of `361`.** All nine remaining
unrostered fast unit suites joined `test/bb_agent/unit_runner.clj` in the same
commit as Wave 15's own four (`blood-chat-brain-test`,
`blood-codemode-brain-test`, `tool-blood-brain-test`, `blood-brain-ops-test`),
and `bb test-roster` now reads **`361` files on disk, `359` named / `359`
required, `0` ghosts, `0` run-but-not-required, `0` unparsed**, with exactly
two names in the NEVER-RUN block: `blood-sync-live-test` and
`blood-watch-live-test`. That is **100% of the fast-unit set** — the only
suites outside the machine-run roster are the pair that shells out to the real
naive binaries, and they are named in the report instead of quietly rotting on
disk.

Three of the Wave 9 additions are live-binary suites —
`blood-chat-repl-cmd-test`, `blood-sync-live-test` and `blood-watch-live-test`
— which shell out to the real `bloodbankai` / `bloodunison` binaries. They are
what makes the CLI surfaces verified against the shipped tools rather than
against a stub.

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
bb blood:bench                # n defaults to 5
bb blood:bench 20             # more samples
bb blood:bench --include-scan # add the fourth row (blood-session-scan)
bb blood:doctor               # per-binary health + one-shot latency
bb blood:doctor --include-scan  # add the fourth probe
bb blood:doctor --baseline      # add the baseline stat row
bb blood:doctor --include-brain # add the brain-search probe (blood-brain-search)
bb blood:bench --include-brain  # add the brain-search row, alone or with --include-scan
```

### Opting the scanner into the benchmark

`bench-session-scan!` cold-starts the native `blood-session-scan` binary on
its own and returns one `bench-binary!` map labelled `blood-session-scan`.
Its opts are `:n` / `:samples` (the sample count, default 5), `:scan-bin`
(an explicit binary path, overriding `$BLOOD_SESSION_SCAN_BIN` and the
`~/.local/bin` default) and `:scan-args` (the argv, default `["--version"]`).
A missing binary is a value (`:error :binary-missing`), never a throw.

`compare-hybrid!` grows a **fourth row** when `:include-scan? true` is passed,
honouring `:scan-bin` / `:scan-args`. Without the flag the trio is unchanged —
the default benchmark stays a three-row measurement of what it always was. The
label column is widened to `%-18s` precisely so `blood-session-scan` fits
without truncating.

### Opting the brain search in too (v2.105.0)

`bench-brain-search!` is the same shape one kernel over: it cold-starts
`blood-brain-search` and returns one `bench-binary!` map labelled
`blood-brain-search`. Opts are `:n` / `:samples` (default 5), `:brain-bin`
(explicit path, else `$BLOOD_BRAIN_SEARCH_BIN`, else `~/.local/bin`) and
`:brain-args` (default `["--version"]`). `:include-brain? true` appends it
as one more row on the end of the vector — a fourth when the scanner is not in
play, a fifth when `--include-scan` is also given, because the two flags
compose rather than replace each other. A missing binary stays a value
(`:error :binary-missing`), never a throw, so both rows can be asked for on a
machine that only has one of the kernels.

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
/blood sync [--apply]     sync Beads tasks into the BloodBankai store
/blood watch [--save]     latency-drift watch against the saved baseline
/blood scan [path]        forensic counts over session .edn logs
/blood brain <query>      ranked full-text search over the brain corpus
/blood help               show this message
```

The prefix is `@bot`-tolerant (`/blood@somebot doctor` parses the same).
`repl` keeps its raw remainder — `assert triple(4) == 12` is one expression,
not three tokens — while `bankai`/`unison` args split on whitespace, because
those are argv.

`scan` takes one optional path. The explicit path wins, then the caller's
`:scan-path` option, then the default `<theseus home>/state/sessions` — a blank
path is not a path. The reply is the scanner's own one-line summary
(`blood-session-scan [blood]: 348 files (… B) | turns=… halted=… | tools=…
errors=… denied=… | cce=…`), rendered inside the same `safe` wrapper every
other `/blood` subcommand uses, so a throwing scanner comes back as a
sentence and never as a stack trace.

Examples:

```
/blood doctor
/blood bankai list --human
/blood unison version
/blood repl assert triple(4) == 12
/blood sync
/blood sync --apply
/blood watch
/blood watch --save
/blood scan
/blood scan /path/to/session.edn
/blood brain class of defect
/blood brain "session pruning"
```

### Tool surface (provider-facing)

The Blood schemas live in `bb-agent.tool.blood-schema`; the provider-facing
registry is `src/bb_agent/tools.clj` (`definitions`, `optional-tools`) and the
dispatcher is `src/bb_agent/tool.clj` (`handlers`).

- `blood_bankai` actions: `prime`, `list`, `ready`, `show`, `create`,
  `pipeline`, `formula-presets`, `snapshot`, `branch-list`
- `blood_unison` actions: `version`, `eval`, `type`, `hash`, `format`,
  `lsp-diag`, `verify`, `metrics`

`blood_session_scan` — **no action enum**: both arguments are optional.
`path` defaults to `<theseus home>/state/sessions`, and `no-fallback` (plus
the run opts `bin` and `timeout`) forwards to the scanner adapter. It sits in
`session-scan-definition` / `session-scan-handlers`, deliberately *beside*
`definitions` and `handlers`: the two store tools' schema is gated end-to-end
against the dispatcher, and the scan tool joins the advertised registry on
its own seam.

**Wave 14 made that seam live** (§14): `blood_session_scan` is now wired into
`tools/definitions` and `tools/optional-tools` in `src/bb_agent/tools.clj`,
and `blood/session-scan-handlers` is merged into the handler map in
`src/bb_agent/tool.clj`, so `discover_tools` finds the schema and
`tool/handle-tool-request` can run the tool. It still ships dormant by
default — it lives in `optional-tools`, so a deployment has to opt in through
`:tools/enable-optional` before it reaches a prompt.

**Wave 15 made the second one live** (§15): `blood_brain_search` is wired the
same way — schema in `tools/definitions`, name in `tools/optional-tools`,
`blood/brain-search-handlers` merged in `tool.clj` — with `query` as its only
required argument. Dormant by default, same gate.

The action enums in the advertised schema are **read from the dispatcher**, not
restated, so a new action cannot appear on one side only. `validate-args` is a
pure pre-flight: it answers "would the dispatcher reject this?" and never
touches the filesystem or runs a binary.

### CLI tasks (`bb.edn`)

```bash
bb blood:doctor [--include-scan] [--baseline]
bb blood:bench [n-samples] [--include-scan]
bb blood:repl "assert 1u64 == 1u64"
bb blood:repl            # reads REPL lines from stdin, session persists
bb blood:sync [--beads-file PATH] [--apply] [--limit N]
bb blood:watch [--save] [--n N]
bb blood:scan [dir-or-file.edn]
bb blood:brain <query>           # ranked search over the brain markdown corpus
```

`bb blood:repl` exits 1 when the evaluation is not `:ok?`. Its history and
session files can be relocated with `BLOOD_REPL_HISTORY` and
`BLOOD_REPL_SESSION` — see §5.

Two flags are opt-in on the two report tasks (§13): `--include-scan` adds the
scanner as a fourth row/probe on both `bb blood:doctor` and `bb blood:bench`,
and `--baseline` adds the baseline stat row to `bb blood:doctor`. A bare
invocation passes exactly the options it always passed, so neither task's
default report grew a section nobody asked for.

`bb blood:sync` is the registered task wrapping `bb-agent.blood-sync-cli`. A
dry run is the default and `--apply` is the flag an operator has to type, so a
mistyped command line cannot create tasks:

```bash
bb blood:sync --help
bb blood:sync --beads-file .beads/tasks.edn            # dry run
bb blood:sync --beads-file .beads/tasks.edn --apply    # write
bb blood:sync --beads-file .beads/tasks.edn --limit 10
```

`bb blood:watch` reads or records the latency baseline. The baseline path
comes from `BLOOD_BENCH_BASELINE`, defaulting to
`~/.theseus/blood_bench_baseline.edn`; `--save` benchmarks the trio and writes
a new baseline, and the task exits 1 when the watch reports drift:

```bash
bb blood:watch
bb blood:watch --save
bb blood:watch --n 20
```

`bb blood:brain <query>` (Wave 14) runs the native `blood-brain-search`
kernel over `<theseus home>/brain` with a limit of 10 hits, prints the
adapter's own ranked lines through `format-results`, exits 1 when the search
fails and exits 2 on a blank query. A missing native binary is not a failure:
the adapter falls back to the pure-Babashka scan, and the header line says
which engine answered (`[blood]` or `[babashka]`).

```bash
bb blood:brain class of defect
bb blood:brain "session pruning"
```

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

### Persistence — history and session

`bb blood:repl` keeps two files, both under `~/.theseus` by default:

| File | Env override | Contents |
|---|---|---|
| `~/.theseus/blood_repl.history` | `BLOOD_REPL_HISTORY` | one line per non-blank input, oldest first |
| `~/.theseus/blood_repl_session.edn` | `BLOOD_REPL_SESSION` | `{:defs [...] :engine ...}` as EDN |

- **On startup the session file is loaded when present**, so a restart resumes
  where the last REPL stopped: the accumulated definitions come back and the
  engine is restored (an unknown engine falls back to the default rather than
  being trusted).
- **Every non-blank interactive line is appended to history.** Blank lines are
  dropped; a line equal to the previous entry is dropped, so only consecutive
  duplicates go and a genuine revisit survives. The file is capped at
  `default-max-history` = **200** entries, oldest falling off the front.
- **The session is written back after a change** — a new definition or a
  different engine — not after every keystroke.
- `:history` prints the most recent **20** entries, numbered; `:save` writes
  the session file now.
- Writes are atomic (temp file + rename) and owner-only (`0600`), via
  `bb-agent.atomic-io`; a reader never observes a half-written file, and the
  history append takes a companion lock so two REPLs sharing one file cannot
  interleave.
- A missing or corrupt file reads as an empty history / no session: **a REPL
  that cannot find its memory still starts.**
- Only `:defs` and `:engine` are kept in the session file, so it stays a clean
  record of REPL state rather than a dump of every receipt key.

---

## 6. Beads → BloodBankai: the sync pipeline

Three surfaces, one core — `bb-agent.blood-bankai-sync`.

The core is almost pure. `bead->bankai-spec` maps one bead onto one create-arg
map: the bead id survives as the `bead:<id>` label, the status as
`status:<open|in_progress|blocked|done>`, priority is normalised to `0..4`
(`priority->number` accepts `:p0`, `"P2"` and `2` alike, and an unknown value
yields `nil` rather than a guess). `plan-sync` decides new vs. duplicate: a
bead is skipped when an existing task shares its **normalized title**
(trimmed, whitespace-collapsed, lower-cased) or carries its `bead:<id>` label.
Duplicates inside the bead list itself are skipped the same way, so the plan
stays idempotent. `sync!` is the only effectful seam: it lists the store (or
takes a pre-read `:existing-tasks`), then creates whatever the plan says is
new. `:dry-run? true` plans and creates nothing.

One rule runs through all three surfaces: **the Beads file is read-only.**
Nothing in this pipeline writes `.beads/tasks.edn`; the only state that can
change is inside the BloodBankai store, and only under an explicit apply.

### `/blood sync [--apply]` (chat)

`parse-command` returns `{:command :sync :apply? bool :args <rest>}` — the
`--apply` switch is recognised in any casing and stripped out of the rest.
`handle-command!` delegates to `sync!` with the beads taken from the caller's
`:beads` option (default: none — the chat router has no Beads reader of its
own) and `:dry-run?` forced to `(not apply?)`. **The operator's flag wins over
any ambient option**, so a chat line cannot write by accident.

The summary is one phone-sized sentence carrying the same three counts in both
modes, so no reader has to guess which number moved:

```
Dry run: 1 task to create, 0 tasks created, 1 task skipped. Nothing written - re-run with --apply.
Applied: 1 task to create, 1 task created, 0 tasks skipped.
```

A missing binary is a plain sentence (`bloodbankai binary not found. Install
it, or point the environment at it.`), a failed list says nothing was created,
a partial create reports how many of the planned tasks actually landed, and a
delegate that throws comes back as prose.

### `bb-agent.blood-sync-cli` (standalone)

`parse-args` handles `--beads-file PATH`, `--apply`, `--limit N`, `--help` (and
the `=` spellings of the two valued flags). An unknown flag is reported as
`:unknown` and a flag whose value is missing or malformed as `:error` — **a
typo must never look like a successful run.**

`load-beads-readonly` opens the file for reading and parses it with
`clojure.edn`, so it structurally cannot write. It accepts a vector of bead
maps, a map carrying `:tasks` or `:beads`, or a map of bead maps keyed by bead
id (the key supplies the id when the bead lacks one). Failure is a value:
`:file-missing`, `:not-a-file`, `:unreadable`, `:invalid-shape`, `:no-path`.

`-main` **returns an exit code instead of calling `System/exit`**, so the
behaviour is testable; 0 on success, 1 on an unknown argument, a bad argument
value, a missing file, or a failed sync. A dry run is the default — `--apply`
is a flag an operator has to type, so a mistyped command line cannot create
tasks.

---

## 7. Code Mode — `bindings-map` quick reference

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
| `bbk-sync-plan` | Plan the Beads → BloodBankai migration, touching nothing. | `blood-bankai-sync/plan-sync` |
| `bbk-sync!` | Create the BloodBankai tasks missing for a set of beads. | `blood-bankai-sync/sync!` |
| `bu-eval` | Evaluate one expression with bloodunison. | `blood-unison/eval-expr` |
| `bu-type` | Report the inferred type of one expression. | `blood-unison/type-expr` |
| `bu-hash` | Content hash of one expression. | `blood-verify/content-hash` |
| `bu-lsp` | LSP diagnostics for one file, parsed. | `blood-verify/lsp-check-file!` |
| `bu-verify` | Verify one named snippet inside source. | `blood-verify/verify-snippet!` |
| `brepl-eval!` | Evaluate a Blood expression in a REPL session. | `blood-repl/eval!` |
| `doctor!` | Health and latency report for the Blood toolchain. | `blood-doctor/doctor!` |
| `watch!` | Check the hybrid toolchain against a saved latency baseline. | `blood-health-watch/check!` |
| `scan-sessions!` | Scan Theseus session logs for forensic counts. | `blood-session-scan/scan!` |
| `search-brain!` | Ranked full-text search over the brain markdown corpus. | `blood-brain-search/search!` |
| `helpers-doc` | This description of every helper. | — |

`helpers-doc` and `bindings-map` both read from one private `helper-entries`
list, so the two cannot drift apart. That list now carries **17 helpers** —
`scan-sessions!` was the sixteenth and `search-brain!` (v2.105.0) is the
seventeenth — and `helpers-doc` prints every one of them.

Notes:

- `brepl-eval!` is the only stateful helper. It hands the session back inside
  its receipt: `(brepl-eval! expr)` starts fresh, `(brepl-eval! session expr)`
  continues one.
- `bbk-create!` takes one map carrying both task fields (`:title`
  `:description` `:priority` `:kind` `:parent` `:labels`) and run opts
  (`:bin` `:timeout` `:cwd` `:extra-env`).
- `bbk-sync-plan` takes `[beads existing-tasks]` and returns the plan
  `{:to-create [...] :skipped [...] :existing-count n}`.
- `bbk-sync!` takes `[beads]` or `[beads opts]`; the opts carry `:dry-run?`
  `:cwd` `:bin` `:existing-tasks` plus anything `blood-bankai` accepts
  (`:timeout` `:extra-env`). One argument means an empty opts map.
- `watch!` takes `[baseline-path]` or `[baseline-path opts]`; the opts carry
  `:n`, `:plan`, `:bins`, `:max-regression-pct` and `:update-baseline?`. With
  no baseline on disk the check reads healthy — a machine nobody has
  baselined yet has nothing to have drifted from.
- `bu-hash` returns `{:ok? bool :hash str-or-nil :err str}`; `bu-verify`
  returns `{:ok? bool :name str :out str :err str}`; `bu-lsp` returns the raw
  receipt plus `:diagnostics` (vector of `{:line :col :message :raw}`) and
  `:clean?`.
- `scan-sessions!` takes `[path]` or `[path opts]`. `path` is one `.edn`
  session file or a directory of them; the opts carry `:bin`, `:timeout-ms`
  and `:no-fallback?`. The receipt is the scanner's own:
  `{:ok? bool :engine :blood|:babashka :data {...}}` — the `:engine` says
  which muscle ran, the `:data` says what it counted, and `:no-fallback? true`
  turns a missing binary into a loud `:binary-missing` instead of a quiet
  Babashka scan.
- `search-brain!` takes `[query]`, `[dir query]` or `[dir query opts]`. One
  argument reads the default corpus (`<theseus home>/brain`), two name the
  directory, three pass the adapter's opts straight through. The receipt is
  the kernel's own — `{:ok? bool :engine :blood|:babashka :data {:files_scanned
  n :total_hits n :hits [...]}}` — so a fallback changes the `:engine`, not
  the verdict.

Example splice:

```clojure
(def bm (bb-agent.blood-codemode/bindings-map))
;; in a workflow script environment:
((:bbk-ready bm))
((:bu-eval bm) "1 + 1")
```

---

## 8. Latency drift watch

`bb-agent.blood-health-watch` answers two questions about the hybrid trio:
**did a binary get slower**, and **did a binary that used to answer stop
answering**.

- The metric is the **p50** of the sample set — the same number `blood_bench`
  prints and the same number a latency story gets told in.
- A baseline is one saved bench report, written as EDN atomically (temp file,
  fsync, rename, owner-only) via `bb-agent.atomic-io`. A half-written
  baseline is worse than no baseline, so the write is all-or-nothing.
- **One seam decides where the baseline lives** (ADR 0301).
  `resolve-baseline-path` in `blood_health_watch.clj` is the only resolver:
  `:baseline-path` / `:baseline` opt > `$BLOOD_BENCH_BASELINE` > the default
  `~/.theseus/blood_bench_baseline.edn`, with a blank value treated as unset.
  `blood_doctor.clj` re-exports the constants and delegates,
  `blood_chat.clj` (`/blood watch`) and `bb.edn` (`blood:watch`) both call it,
  so exporting the env var moves chat, doctor and the CLI task in lockstep
  instead of three surfaces disagreeing about where the file is.
- `compare-reports` is **pure**: it takes a baseline and a fresh report and
  returns `{:ok? bool :regressions [...] :missing [...] :improved [...]
  :summary str}`. Everything that touches the disk lives in its own two
  functions (`save-baseline!`, `load-baseline`).
- The materiality threshold is `default-regression-pct` = **25.0**: a p50 may
  grow 25% before the drift counts as a regression, and the same gate in the
  opposite direction keeps a 0.1% wobble out of the "improved" list. **A 0.1%
  wobble is neither an alert nor an improvement** — the report answers "what
  moved", not "what moved today".
- A missing or corrupt baseline is not an error: `load-baseline` returns nil
  and the comparison says `no baseline - nothing to compare`. A baseline we
  cannot read is indistinguishable from a baseline we never wrote, and both
  mean the same thing.
- `check!` runs the live benchmark and compares it. `:update-baseline? true`
  replaces the baseline **only when the check is healthy** — a drifted
  baseline is never overwritten, or the drift would be forgotten.
- `format-alerts` renders one `ALERT` line per regression, one `MISSING` line
  per baseline binary the current report cannot deliver, one `INFO` line per
  material improvement, and a verdict line (`healthy` / `drift`).

---

## 9. Zero-dep graceful degradation contract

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
| `blood-bankai-sync/sync!` | `{:ok? false :error :binary-missing :created [] :skipped [] :planned []}` | the plan is never applied and nothing is created |
| `blood-sync-cli/load-beads-readonly` | `{:ok? false :beads [] :count 0 :error :file-missing \| :not-a-file \| :unreadable \| :invalid-shape \| :no-path}` | the Beads file is opened read-only; a failure never touches it |
| `blood-repl-history/load-history` | `[]` | a missing or corrupt history file reads as an empty history |
| `blood-repl-history/load-session` | `nil` | a missing or corrupt session file reads as no session, never as a wrong one |
| `blood-health-watch/compare-reports` | `{:ok? true :summary "no baseline - nothing to compare"}` | no baseline is a state, not an error |
| `blood-session-scan/scan!` | `{:ok? true :engine :babashka :data {…}}` (pure-Babashka fallback); with `:no-fallback? true` → `{:ok? false :engine :blood :error :binary-missing :bin <bin> :err "binary not found: <bin>"}` | the fallback counts the identical marker set, so a missing binary changes the `:engine`, not the verdict |
| `blood-brain-search/search!` | `{:ok? true :engine :babashka :data {:files_scanned n :total_hits n :hits [...]}}` (pure-Babashka ranked fallback); with `:no-fallback? true` → `{:ok? false :engine :blood :error :binary-missing :bin <bin> :err "binary not found: <bin>"}` | the fallback ranks the same corpus, so a missing kernel changes the `:engine`, not the verdict |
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

## 10. Native Blood kernel — `blood-session-scan`

The first real **Strangler Hybrid** kernel (ADR 0303): a job that used to be
Babashka SCI walking megabytes of session EDN is now a native Blood `v0.0.28`
binary, with the Babashka path kept as the fallback rather than deleted.

Rebuilt on `0.0.28` on 2026-12-30. The port cost exactly one source fix: `scan_path` had
called `scan_path_opts(path, true)` without `?`, which `0.0.23` let slide and the `0.0.28`
effects checker refuses (kernel commit `698fab2`). The prior builds live in
`/Users/moe/theseus/state/blood-023-backup/`; all seven kernels emit byte-identical stdout on both
toolchains (re-verified 2026-12-31 by live `cmp` on real inputs against the kept `0.0.23` builds,
including a real query on `blood-brain-search`: 7/7 exit `0`; earlier receipt in
`/Users/moe/theseus/state/blood-028/parity2.txt`). Each kernel manifest now pins
`toolchain: "0.0.28"` explicitly (1 `toolchain:` entry per `package.blood`).
The upgrade ladder itself rewrites no kernel sources: on a `0.0.23`-pinned package, bare
`blood rewrite --to 0.0.28 --from 0.0.23` exits `2` (below the `0.0.26` minimum checkout pin)
while `BLOOD_TOOLCHAIN=local blood rewrite --to 0.0.28 --from 0.0.23` previews the pin bump only
(exit `0`), and on already-`0.0.28`-pinned kernels it reports `0 files would change.` (exit `0`).
Across the bundled migrations (`~/.blood/toolchains/v0.0.28/share/migrations/`:
`to-0.0.24.blood` 80 `.Note` / 57 `.Rename`, `to-0.0.26.blood` 440 / 146,
`to-0.0.27.blood` 153 / 0, `to-0.0.28.blood` 7 / 0 — 680 `.Note` + 203 `.Rename` total), the
rules rename `std.*` items and note `openssl`/`tls`/`ui` changes these kernels never touch.

| | |
|---|---|
| Binary | `/Users/moe/.local/bin/blood-session-scan` (`230 KB`, `arm64`, Blood `0.0.28`) |
| Source project | `/Users/moe/blood-session-scan` |
| Override | `$BLOOD_SESSION_SCAN_BIN`, or `:bin` in opts (`resolve-bin`) |
| Adapter | `src/bb_agent/blood_session_scan.clj` (`bb-agent.blood-session-scan`) |
| CLI task | `bb blood:scan [dir-or-file.edn]` (defaults to `<theseus-home>/state/sessions`) |
| Chat | `/blood scan [path]` — explicit path > `:scan-path` > `<theseus-home>/state/sessions` |
| Code Mode | `scan-sessions!` — the same kernel, one helper |

**Measured, live:** one pass over **56.46 MB** — `348` session files,
`34,854` tool results — returned all ten markers in **137.49 ms**. The pure
Babashka scan of a *single* marker over the same corpus took **2.03×** longer,
which is the whole argument for putting the scan in the muscle.

`scan!` takes an `.edn` file or a directory of them and returns
`{:ok? true :engine :blood :bin … :data {…}}`; the `:data` map carries
`:files :bytes :turns :halted_turns :progress_halted :tool_results :errors
:denied :cce :old_text_not_found :syntax_refused :telegram_no_chat`. Those keys
are the forensic marker set that ADR 0302's five defect classes were found
with — the scanner and the fix swarm are two halves of one loop.

- **Fallback is a first-class result, not an error.** With no binary present,
  `scan!` runs `scan-text-fallback` per file and returns the same `:data` shape
  with `:engine :babashka`. On this corpus the native and fallback counts were
  identical (`bb-agent.blood-session-scan-test`: 4 tests / 23 assertions).
- `:no-fallback? true` disables the fallback for callers that want a missing
  binary to be loud.
- A hung scan is destroyed (`p/destroy-tree`) and returns
  `{:ok? false :engine :blood :error :timeout :bin … :err "timed out"}`;
  `default-timeout-ms` is **15 000**.
- `format-summary` renders one operator line — engine, file/byte counts, turns,
  halted/`progress_halted`, tools, errors, denials, and each marker count.
- **Doctor and bench can see the scanner, but only when asked.**
  `:include-scan? true` adds one opt-in fourth probe to `doctor!`
  (`blood-session-scan version`, bounded at a 5 s timeout) and one opt-in
  fourth row to `compare-hybrid!` (the `--version` cold start). Both stay
  off by default: a machine without the native binary must still get the
  report it always got, and the default benchmark must still be the three-row
  measurement it always was. Since v2.105.0 the same pair of doors exists for
  the second kernel via `:include-brain?` (§15).

---

## 11. CLI thread isolation — `--new` / `--ephemeral`

Parallel headless CLI workers used to pile into `default.edn` (measured:
`1.78 MB`, `54` turns), so every worker inherited the others' history. ADR 0303
closed that in `src/bb_agent/cli_agent.clj`:

- **`--new` and `--ephemeral`** strip off the front of the argv and run the
  turn under a freshly minted session id, `cli-ephemeral-<12 hex>` (the first 12
  characters of a UUID with its hyphens removed) — `ephemeral-session-id`.
- **`THESEUS_CLI_ISOLATE=1`** does the same without a flag, so a harness can
  isolate every worker it spawns just by setting the environment.
- **An explicit `--thread` / `--session` wins**, and bare `theseus PROMPT` keeps
  its old behaviour exactly — isolation is opt-in, never a surprise default.
- An unknown flag still exits 2 with the usage line (which now lists the new
  flags), so a typo never silently becomes a prompt.
- **Isolation without hygiene is just litter.** Every `--new` worker leaves a
  `cli-ephemeral-<12 hex>.edn` behind and nothing deleted them, so Wave 13 gave
  them a pruner — `prune-stale-ephemeral-sessions!` in `state_hygiene.clj`
  (§13). Durable `default.edn` and `cli-thread-*.edn` are out of its reach by
  construction, which is the property that makes an automatic delete safe to
  run unattended.

---

## 12. Wave 12 — the scan on every surface (v2.102.0, ADR 0304)

The native scanner landed in v2.101.0 as a kernel plus one CLI task. Wave 12
gave it a *surface* everywhere an operator or a script already is, without
changing what it measures.

| Surface | Entry point | What it does |
|---|---|---|
| Chat | `/blood scan [path]` | Parses `:scan`, resolves explicit path > `:scan-path` > `<theseus home>/state/sessions`, renders `blood-session-scan/format-summary` inside the same `safe` wrapper every other `/blood` subcommand uses — a throwing scanner is a sentence, never a stack trace. |
| Code Mode | `scan-sessions!` | Wrapped in `safely`, so a missing binary or a throwing adapter comes back as `{:ok? false :error :exception :err "…"}`. Exposed through the single-source `helper-entries` list, now **16 helpers** (**17** since v2.105.0 added `search-brain!`, §15). |
| Doctor | `:include-scan? true` | Adds one opt-in fourth probe (`blood-session-scan version`) under a bounded 5 s timeout. The default three-probe report is unchanged. |
| Bench | `bench-session-scan!`, `:include-scan? true` | Cold-starts `blood-session-scan --version` on its own, or appends it as a fourth row in `compare-hybrid!`. |
| CLI | `bb blood:scan [dir-or-file.edn]` | Shipped in v2.101.0; unchanged here. |

The rule is the one the rest of the layer obeys: **the scanner is opt-in
everywhere, and absence is a value.** `:include-scan?` is false by default
because a machine without the native binary must still get the report it
always got; `:no-fallback? true` turns the Babashka fallback into a loud
`:binary-missing` for callers that want the native path or nothing at all.

Wave 12 also closed the roster gap. `blood-session-scan-test`,
`cli-agent-isolate-test`, `blood-chat-repl-cmd-test` and
`blood-doctor-baseline-test` joined `test/bb_agent/unit_runner.clj`, and the
four new scan suites — `blood-chat-scan-test`, `blood-codemode-scan-test`,
`blood-doctor-scan-test`, `blood-bench-scan-test` — landed with the wave.
`bb test-roster` read **`338` named / `338` required, `0` ghosts, `0`
unparsed** (ADR 0304).

---

## 13. Wave 13 — the tool, the flags, and the hygiene a swarm pays for (v2.103.0, ADR 0305)

Wave 12 put the scanner on every *operator* surface. Wave 13 put it on the
**provider** surface, gave the two report tasks their opt-in flags, and closed
the two pieces of runtime friction a six-worker swarm kept paying for. Built as
a 6-worker, fully disjoint-file-ownership swarm on `theseus v2.102.0 --new`.

| Lane | Files | What it did |
|---|---|---|
| Tool | `tool/blood_schema.clj`, `tool/blood.clj` | `blood_session_scan` — one tool, both args optional (§4) |
| CLI  | `bb.edn` | `--include-scan` / `--baseline` on `blood:doctor`, `--include-scan` on `blood:bench` |
| Gate | `repl.clj` | `:repl-gate` no longer blocks edits under `test/` |
| Hygiene | `state_hygiene.clj` | `prune-stale-ephemeral-sessions!` for `cli-ephemeral-*.edn` |
| Roster | `test/bb_agent/unit_runner.clj` | four Wave 12 suites registered → `342` / `342` |

### Test-tree `:repl-gate` exemption

`repl-gate-blocked?` keeps every guard it had — `:repl/enforce` on, a mutating
file tool (`write_file` `edit_file` `clj_edit`), a Clojure source path, and no
successful `repl_eval` yet this turn — and adds one exclusion:
`test-clojure-file?`. A path matching `(^|/)test/.*\.(clj|cljc|cljs|bb)$` no
longer needs a REPL eval before an edit, because a brand-new test file has
nothing to eval against yet and `unit_runner.clj` is a registry, not a
namespace under test.

The gate still covers production `src/**/*.clj`, and it still covers lookalike
paths (`contest/`, `latest/`) — the pattern is anchored on a real `test/`
segment, not the substring. Read-only `clj_edit` ops (`list_forms`, `read_form`)
stay exempt exactly as before. `repl-test` with
`repl-gate-test-exempt-test`: **15 tests / 151 assertions**.

### `prune-stale-ephemeral-sessions!`

The pruner touches **one shape** and only when every guard agrees:

| Guard | Meaning |
|---|---|
| name matches `^cli-ephemeral-.+\.edn$` | `default.edn` and `cli-thread-*.edn` can never match — durable sessions are out of reach by construction |
| `fs/regular-file?` and not `fs/sym-link?` | never follow a link out of the directory, never delete a directory |
| mtime strictly older than the TTL | `default-stale-ephemeral-ttl-ms` = **7 days**: far longer than any worker run, short enough that the trail drains itself |

Options are `:ttl-ms`, `:now-ms` (injectable, so the age boundary is testable
without waiting a week) and `:dry-run?`, which reports what would go and
deletes nothing. The receipt is
`{:scanned n :pruned [...] :kept [...] :reasons {...} :dry-run? bool}`, with
`scanned = (count pruned) + (count kept)` and a reason per kept file
(`:symlink`, `:not-a-file`, `:vanished`, `:recent`, `:delete-failed`) — a
**delete that failed is a kept file with a reason**, never a silent
half-success. A missing sessions directory is an empty receipt, not a throw.
`state-hygiene-lock-test` + `state-hygiene-ephemeral-test`: **26 tests / 112
assertions**.

### The opt-in CLI flags

`bb blood:doctor` and `bb blood:bench` strip a bare `--` and then read
`:include-scan?` / `:baseline?` off the remaining args; everything else keeps
its old meaning, so `bb blood:bench 20` is still twenty samples and a bare
invocation still prints the report it always printed. The flags exist because
the fourth probe and fourth row are genuinely optional (§3, §10): a machine
without the native binary must still get the default report, and the default
benchmark must still be the three-row measurement. `blood-scan-flags-test`:
**6 tests / 17 assertions**.

### `blood_session_scan` — the tool

One tool, **no action enum**; both arguments are optional.

| Piece | Where | Shape |
|---|---|---|
| Name | `blood-schema/session-scan-tool-name` | `"blood_session_scan"` |
| Schema | `blood-schema/session-scan-definition` | `path`, `no-fallback`, `bin`, `timeout` — all optional |
| Handler | `blood/run-blood-session-scan-tool` | always a `common/ok-result` / `common/error-result`, never a throw |
| Registry | `blood/session-scan-handlers` | `{"blood_session_scan" #'run-blood-session-scan-tool}` |

- `path` absent → `default-scan-path` = `<theseus home>/state/sessions`.
- **`flag-on?` is the seam that matters.** A model that spells the flag
  `"true"`, `"1"`, `"yes"` or `"on"` means yes; one that spells it `"false"`
  means no — even though every non-nil string is truthy in Clojure. Reading
  `"false"` as yes would *invert* the flag, so the string-boolean read lives in
  one private helper rather than in the argument heal, which does not reach
  this seam yet. `no-fallback` is accepted under `:no-fallback`, `:no_fallback`
  and `:no-fallback?`.
- `scan-opts` maps the tool's `:timeout` onto the adapter's `:timeout-ms` and
  forwards `:bin` / `:no-fallback?` **only when present**, so the adapter's own
  defaults hold instead of being overwritten by an always-on merge.
- A successful scan returns `:path`, `:engine`, `:data` and the scanner's own
  one-line `:summary`. A failure goes through `common/error-result`, and only
  `:binary-missing` sets `:executed? false` — "we never ran it" and "it ran and
  came back bad" stay distinguishable.
- `session-scan-handlers` sits *beside* `handlers`, and the definition sits
  *beside* `definitions`, on purpose: the two store tools' schema is gated
  end-to-end against the dispatcher, and mixing an unadvertised tool into that
  set would weaken the gate. This schema is the seam the tool-table step wires
  to.

All three tool suites together — `tool-blood-test`, `tool-blood-schema-test`,
`tool-blood-scan-test` — **35 tests / 480 assertions**.

### Wave 13 receipts

- `bb lint` over all nine modified/new Clojure files → `errors: 0, warnings: 0`,
  exit `0`.
- All nine Wave 13 suites plus the cross-module E2E suite → **99 tests, 998
  assertions, 0 failures, 0 errors**.
- `bb test-roster` → **`342` named / `342` required, `0` ghosts, `0` unparsed**.

---

## 14. Wave 14 — Strangler Hybrid Kernel #2, live scan wiring, and the heal that prunes litter (v2.104.0, ADR 0306)

Wave 13 put the scanner on the provider surface but left the wire unconnected.
Wave 14 made it live, added the **second Strangler Hybrid kernel**
(`blood-brain-search`), and handed the ephemeral-session litter to `bb heal`.

| Lane | Files | What it did |
|---|---|---|
| Kernel | `src/bb_agent/blood_brain_search.clj`, `bb.edn` | `blood-brain-search` (295 KB, arm64) + `bb blood:brain <query>` |
| Wiring | `src/bb_agent/tools.clj`, `src/bb_agent/tool.clj` | `blood_session_scan` live in `definitions` / `optional-tools` / `handlers` |
| Hygiene | `src/bb_agent/self_heal.clj` | `bb heal` prunes stale `cli-ephemeral-*.edn` sessions |
| Roster | `test/bb_agent/unit_runner.clj` | four Wave 13 unit suites registered → `346` / `346` |

### Kernel #2 — `blood-brain-search`

The second native Blood kernel (the first was `blood-session-scan`, §10): a
ranked full-text search over the Theseus brain corpus, where the corpus is
markdown-heavy and a naive Babashka walk is exactly the shape that belongs in
the muscle.

| | |
|---|---|
| Binary | `/Users/moe/.local/bin/blood-brain-search` (`295 KB`, `arm64`, Mach-O) |
| Source project | `/Users/moe/blood-brain-search` |
| Override | `$BLOOD_BRAIN_SEARCH_BIN`, or `:bin` in opts (`resolve-bin`) |
| Adapter | `src/bb_agent/blood_brain_search.clj` (`bb-agent.blood-brain-search`) |
| CLI | `bb blood:brain <query>` — searches `<theseus home>/brain`, limit 10 |

**Measured, live:** one pass over the **22 MB** brain corpus — **307**
markdown files — with full term-frequency counting, path-match boost,
multi-term bonus, best-line snippet extraction and the final sort took
**66.47 ms**. That is **2.00×** faster than Babashka doing bare
`str/includes?` over the same corpus. The kernel's own receipts:
`blood test 2/2`, `blood check`, and `blood lint` with 0 findings.

`search!` takes a directory and a query and returns
`{:ok? true :engine :blood :bin … :data {:files_scanned n :total_hits n :hits
[...]}}`, where each hit carries `:path :score :matched_terms :line :snippet`.

- **The fallback is a first-class result, not an error.** With no binary
  present, `search!` walks `**.md` / `**.txt` in pure Babashka, counts
  occurrences per term, boosts path matches and returns the same `:data`
  shape with `:engine :babashka`. The parity test
  (`blood-brain-search-test`: 4 tests / 18 assertions) asserts that the
  native and fallback paths agree on the **top hit and the score** — not
  merely that both return something.
- `:no-fallback? true` makes a missing binary loud (`:error :binary-missing`)
  for callers that want the native path or nothing.
- A hung search is destroyed (`p/destroy-tree`) and returns
  `{:ok? false :engine :blood :error :timeout :bin … :err "timed out"}`;
  `default-timeout-ms` is **15 000**.
- `format-results` renders one operator block — engine, files scanned, total
  hits, and one `[score] path:line — snippet` line per hit.

### `blood_session_scan`, live

Wave 13 shipped the schema and the handler and left the wire unconnected:
`tools/definitions` never carried the scan schema, so no provider could see
it, and `tool/handlers` never merged the scan handlers, so a discovered tool
could not be run. Wave 14 closed both halves:

| Seam | File | What it now does |
|---|---|---|
| Schema | `src/bb_agent/tools.clj` | `blood-session-scan-definition` joins `definitions`; `blood-session-scan-tool-name` joins `optional-tools` |
| Dispatch | `src/bb_agent/tool.clj` | `blood/session-scan-handlers` merges into the handler map |
| Contract | `test/bb_agent/blood_scan_tool_wiring_test.clj` | 8 tests / 34 assertions over the wiring |

The load-cycle workaround is why `tools.clj` resolves the schema with a late
`require` instead of the `:require` form: `bb-agent.tool.blood-schema` pulls
`bb-agent.tool.blood` → `bb-agent.tool.common` → `bb-agent.tools`, and a load
cycle is an error, not a warning. The schema still lands in `definitions`
eagerly, so the registry stays one source of truth.

The tool stays **dormant by default** — it is in `optional-tools`, so a
deployment must opt in through `:tools/enable-optional` before it appears in a
prompt, and the dispatcher refuses it until then.

### `bb heal` prunes the ephemeral litter

Wave 13 wrote the pruner (`state-hygiene/prune-stale-ephemeral-sessions!`)
and gave it a home in the hygiene module, but nothing ran it. Wave 14 wired
it into `src/bb_agent/self_heal.clj`, the engine behind `bb heal`:

- `stale-ephemeral-session-files` is the **report seam** and is always a dry
  run: it calls the pruner with `:dry-run? true` and returns the names
  `bb heal` would delete, so the report is produced by the same code that
  decides what is deletable.
- `diagnose` carries them as `:stale-ephemeral-sessions`, and
  `plan-fs-directives` turns each name into a `:fs/delete` directive tagged
  `:stale-ephemeral-session` — the plan is pure data, the directive executor
  is what touches disk.
- `heal!` under `:apply? true` runs those directives and counts the
  **observed deletions** into `:pruned-ephemeral-sessions`; the applied line
  reads `pruned-ephemeral-sessions=2`, and the dry-run line reads
  `stale-ephemeral-sessions=2` and still advertises `--apply`.
- `self-heal-ephemeral-test` (9 tests / 20 assertions) covers the whole arc
  against a throwaway temp home: diagnosis does not delete, a stale name
  becomes exactly one delete directive, `--apply` deletes the stale file and
  keeps both a fresh ephemeral session and `default.edn`, a missing sessions
  directory is a no-op, and an explicit `:ttl-ms` overrides the 7-day default.

### Wave 14 receipts

- `bb lint` over all eight modified/new Wave 14 Clojure files →
  `errors: 0, warnings: 0`, exit `0`.
- All six Wave 14 suites plus the cross-module E2E suite → **48 tests, 354
  assertions, 0 failures, 0 errors**.
- `bb test-roster` → **`346` named / `346` required, `0` ghosts, `0`
  unparsed**.

---

## 15. Wave 15 — full `blood-brain-search` parity and a closed roster (v2.105.0, ADR 0307)

Wave 14 landed kernel #2 and one CLI task. Wave 15 gave that kernel the same
five-surface parity the scanner already had, then closed the roster for good.
Six disjoint lanes, one file group each — chat, Code Mode, tool wiring, ops
(doctor + bench), roster, docs — so no two workers wrote the same file.

| Lane | Files | What it did |
|---|---|---|
| Chat | `src/bb_agent/blood_chat.clj` | `/blood brain <query>` — parses `:brain`, renders through `safe` |
| Code Mode | `src/bb_agent/blood_codemode.clj` | `search-brain!`, 1/2/3-arity, `safely`-wrapped → **17 helpers** |
| Tool | `tool/blood_schema.clj`, `tool/blood.clj`, `tools.clj`, `tool.clj` | `blood_brain_search` live in `definitions` / `optional-tools` / `handlers` |
| Ops | `blood_doctor.clj`, `blood_bench.clj` | opt-in `:include-brain?` probe in `default-probes` / `bench-brain-search!` row |
| Roster | `test/bb_agent/unit_runner.clj` | 13 suites registered → `359` / `359` |
| Docs | `docs/BLOOD_HYBRID.md` | this file, brought through `v2.104.0` / ADR `0306`; extended to ADR `0308` in §16 |

### `/blood brain <query>`

`parse-command` recognises `brain` and keeps the **whole remainder** as
`:query`, trimmed but never split on whitespace — `class of defect` is one
query, not three tokens, exactly the way `repl` keeps its raw remainder.

- The corpus is `:brain-dir` when the caller passes a non-blank one, else
  `(str (config/home) "/brain")`; a blank `:brain-dir` is not a path, so it
  falls through to the default the way a blank scan path does.
- `:brain-limit` caps the hits, default **10**.
- The reply is `blood-brain-search/format-results` over `search!` — the
  adapter's own ranked block, engine label included — inside the same `safe`
  wrapper every other `/blood` subcommand uses, so a throwing kernel is a
  sentence and never a stack trace.
- A blank query is a usage sentence plus the usage block, never a search of the
  empty string.

### Code Mode `search-brain!`

The seventeenth helper, wrapped like the other sixteen:

```clojure
(search-brain! "class of defect")            ; default corpus
(search-brain! "/path/to/corpus" "roster")   ; explicit directory
(search-brain! dir "roster" {:limit 5})      ; explicit directory + adapter opts
```

Because it reads the shared `helper-entries` list, `helpers-doc` and
`bindings-map` grew together — the list is **17 helpers**, not 16, and both
surfaces print the same sentence about it.

### `blood_brain_search` — the optional tool

Same shape as `blood_session_scan` (§13), one seam over:

| Piece | Where | Shape |
|---|---|---|
| Name | `blood-schema/brain-search-tool-name` | `"blood_brain_search"` |
| Schema | `blood-schema/brain-search-definition` | `query` required; `dir`, `limit`, `no_fallback`, `bin`, `timeout` optional |
| Handler | `blood/run-blood-brain-search-tool` | always an `ok-result` / `error-result`, never a throw |
| Registry | `blood/brain-search-handlers` | `{"blood_brain_search" #'run-blood-brain-search-tool}` |

It joins `tools/definitions` eagerly and `tools/optional-tools` for the
advertisement gate, and `blood/brain-search-handlers` merges into the
dispatcher map beside the store handlers and the scan handlers. `dir` defaults
to `<home>/brain`, `no-fallback` makes a missing kernel loud instead of quietly
Babashka, and a successful search returns the kernel's own `:summary` line
alongside the hits. **Dormant by default**, exactly like the scan tool: a
deployment opts in through `:tools/enable-optional` before a provider ever sees
it.

### Doctor and bench can see the kernel — when asked

`:include-brain? true` appends one probe in `default-probes`
(`blood-brain-search version`, resolved through `brain-search/resolve-bin` and
run under a bounded timeout) and appends one row in `compare-hybrid!` via
`bench-brain-search!`, honouring `:brain-bin` / `:brain-args` with
`["--version"]` as the default argv. Both stay off by default for the reason
the scan probes do: a machine without the native binary must still get the
report — and the three-row benchmark — it always got. Measured on this build:
`(count (default-probes {:include-brain? true}))` → `4`, and `compare-hybrid!`
with both flags returns five rows.

**The flags are wired** (v2.105.0): `bb blood:doctor`, `bb blood:bench` and
`bb blood:watch` all accept `--include-brain`, parsed as a string-boolean
(`(boolean (some #{"--include-brain"} args))`) exactly like `--include-scan`,
and `blood:bench` strips both flags before it tries to parse the sample count
so `bb blood:bench 20 --include-brain` still reads `n = 20`. `bb blood:doctor`
also gained `--include-brain` alongside `--include-scan` / `--baseline`.

### A closed roster — 359 of 361

Wave 15 registered **all nine** remaining unrostered fast unit suites in
`test/bb_agent/unit_runner.clj` — the three Wave 14 suites that had landed on
disk unwired (`blood-brain-search-test`, `blood-scan-tool-wiring-test`,
`self-heal-ephemeral-test`) and six swarm/session suites
(`file-edit-swarm-fixes-test`, `hybrid-batch-test`, `session-journal-test`,
`session-ops-test`, `state-hygiene-lock-test`, `swarm-parallel-test`) — plus
its own four. That is the whole `346 → 359` jump: `unit_runner.clj` named
`279` namespaces at `v2.104.0` and `292` at `v2.105.0`, and the one name that
left the file (`state-hygiene-ephemeral-test`) was replaced by
`state-hygiene-lock-test` in the same edit, so thirteen suites crossed the
line. The machine agrees:

```
test roster: 361 file(s) on disk | 359 named by a run-tests call | 359 required
NEVER-RUN (2) — on disk, no runner names it, so it looks covered and asserts nothing:
  bb-agent.blood-sync-live-test [test/bb_agent/blood_sync_live_test.clj]
  bb-agent.blood-watch-live-test [test/bb_agent/blood_watch_live_test.clj]
ghost: 0
run-but-not-required: 0
unparsed: 0
```

That is **100% of the fast-unit set**: the only two suites outside the roster
are the pair that shells out to the real binaries, and the report names them
rather than letting them look covered.

Read that block as a *receipt on the v2.105.0 cut*, not a constant. The same
command run on this machine a few commits later printed **`364` file(s) on disk
| `359` named | `359` required | `0` ghosts | `0` run-but-not-required | `0`
unparsed**, with five names under NEVER-RUN — the two live suites plus three
suites that landed on disk from separate in-flight work
(`blood-codegraph-test`, `blood-health-watch-kernels-test`,
`blood-telegram-read-only-test`). Those three are not Blood-parity suites and
are not claimed here. The number worth reading is the **gap between "on disk"
and "named"**, and the report prints exactly that gap — a suite on disk that no
runner names still looks covered, which is why the census is a task and not a
sentence in a doc.

### Wave 15 receipts

- `bb lint` over every Wave 15 Clojure file → `errors: 0, warnings: 0`, exit `0`.
- The four Wave 15 suites, run together on this machine —
  `bb-agent.blood-chat-brain-test`, `bb-agent.blood-codemode-brain-test`,
  `bb-agent.tool-blood-brain-test`, `bb-agent.blood-brain-ops-test` → **`Ran 70
  tests containing 271 assertions. 0 failures, 0 errors.`** Those four are the
  count above the line; ADR 0307's lane receipts (chat `39` / `101`, tool +
  wiring + advertisement `33` / `171`, doctor/bench ops `75` / `275`, Code
  Mode E2E `17` / `240`) are wider groups that each re-run a neighbouring
  suite, so they are cited per lane rather than summed into one figure.
- `bb test-roster` → **`359` named / `359` required**, `0` ghosts, `0`
  unparsed, `2` under NEVER-RUN (`blood-sync-live-test`, `blood-watch-live-test`)
  — the two live subprocess suites, excluded on purpose and printed anyway.
- `bb certify` → **100/100 (Grade A+)**, all six gates PASS (`zero-new-deps`,
  `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).
- Housekeeping: the two 0-byte stray root files (`bb`, `ls`) removed; both
  native kernel sources git-initialized (`/Users/moe/blood-session-scan`
  `999ed69`, `/Users/moe/blood-brain-search` `788878d`).

---

## 16. v2.106.0 — the gate that keeps this document honest (ADR 0308)

Not a Blood feature; the reason §15's numbers can be trusted six months from
now.

- **`bb what-changed` protects inline code spans** before it strips markdown, so
a glob or a regex survives the renderer verbatim — `src/**/*.clj` no longer
degrades into `src//.clj`, and `test/.*\.clj` keeps its stars. `render-since`
counts every highlight instead of silently dropping all but the first, `--max
N` bounds the output, and `--json` hands a script `change-intelligence`'s
structured map (`:release-count`, `:total-highlights`, per-release highlights).
- **`bb doctor` `:docs-drift` grew two checks:** `:broken-index-links` — every
relative `](…)` target in `docs/INDEX.md` must exist on disk — and
`:version-mismatch` — `src/bb_agent/version.clj` must agree with the latest
`CHANGELOG.md` header. Live: `[OK] All 296 ADRs indexed; 0 broken links;
version synced; what-changed clean`.
- Those two checks exist precisely to catch what this appendix is: a document
that claims a version, an ADR range or a roster count it no longer has.
Receipts: `bb-agent.what-changed-test` **11 tests / 64 assertions**, `0`
failures, `0` errors; `bb certify` 100/100 with all six gates PASS.

---

## Appendix — ADR map

| Release | ADR | What it added |
|---|---|---|
| v2.91.0 | ADR 0293 | `blood_bankai` + `blood_unison` adapters |
| v2.92.0 | ADR 0294 | Full hybrid layer: `tool/blood.clj`, `blood_repl.clj` (Option A), `blood_doctor.clj`, `blood_verify.clj` |
| v2.93.0 | ADR 0295 | `tool/blood_schema.clj`, `blood_chat.clj` (`/blood` router), `blood_bench.clj` (latency harness), `blood_codemode.clj` (Code Mode helpers) |
| v2.94.0 | ADR 0296 | End-to-end hybrid wiring (`discover_tools`, `bb blood:*`, Telegram `/blood`, `docs/BLOOD_HYBRID.md`) |
| v2.95.0 | ADR 0297 | Wave 6: ADRs `0293`–`0296`, `blood_bankai_sync.clj`, `blood_repl_history.clj`, `blood_hybrid_e2e_test.clj` |
| v2.96.0 | ADR 0298 | Wave 7: REPL history/session CLI wiring (`BLOOD_REPL_HISTORY`, `BLOOD_REPL_SESSION`, `:history`, `:save`), Code Mode `bbk-sync-plan` / `bbk-sync!`, `/blood sync [--apply]`, `blood_sync_cli.clj`, `blood_health_watch.clj`, `docs/INDEX.md` refresh |
| v2.97.0 | ADR 0299 | Wave 8: watch/sync wiring into chat and Code Mode, `blood_chat_watch_test.clj`, `blood_codemode_watch_test.clj`, `blood_tasks_wire_test.clj` |
| v2.98.0 | ADR 0300 | Wave 9: 23/23 Blood suites rostered (`329` named / `329` required), live subprocess smoke tests (`blood_watch_live_test.clj`, `blood_sync_live_test.clj`), `/blood repl` meta-commands documented (`:defs :reset :vm :native :help`), doctor `:baseline?` / `baseline-status` (`stat`-only, never fails `doctor!`) |
| v2.99.0 | ADR 0301 | Single-seam `BLOOD_BENCH_BASELINE` resolution moved into `blood_health_watch.clj` (`resolve-baseline-path`: `:baseline-path`/`:baseline` > env > `~/.theseus/blood_bench_baseline.edn`, blank = unset), delegated by `blood_doctor.clj`, `blood_chat.clj` and `bb.edn` |
| v2.100.0 | ADR 0302 | Session-log forensic fix swarm — 5 runtime defect classes: `shell` `ClassCastException` guards on 9 string seams, `tool_hints` classification (`:not-found` over `:timeout`, syntax refusals not `:permission-denied`), crystallizer hint hygiene (out-of-workspace paths, generic no-op hints), CLI channel gate (`telegram_send_file` omitted with no `:telegram/chat-id`), denial/error preservation across slimming and compaction |
| v2.101.0 | ADR 0303 | Strangler hybrid kernel: native Blood `blood-session-scan` (`263 KB` arm64, `137.49 ms` over `56.46 MB` / `348` files / `34,854` tool calls, graceful Babashka fallback, `bb blood:scan`); CLI isolation `--new` / `--ephemeral` / `THESEUS_CLI_ISOLATE=1` (`cli-ephemeral-<12 hex>`); 5 v2.100.0 suites rostered (`334` named / `334` required) |
| v2.102.0 | ADR 0304 | Wave 12 scan surface wiring: `/blood scan [path]` (`blood_chat.clj`), Code Mode `scan-sessions!` (16 helpers), doctor `:include-scan?` fourth probe (5 s bounded), bench `bench-session-scan!` + `:include-scan?` fourth row, 8 suites rostered (`338` named / `338` required) |
| v2.103.0 | ADR 0305 | Wave 13: test-tree `:repl-gate` exemption (`repl.clj`), `prune-stale-ephemeral-sessions!` (`state_hygiene.clj`, 7-day TTL), `blood_session_scan` tool schema + handler with `flag-on?` string-boolean safety, `bb blood:doctor --include-scan --baseline` / `bb blood:bench --include-scan`, four Wave 12 suites rostered (`342` named / `342` required), docs |
| v2.104.0 | ADR 0306 | Wave 14: native Blood `blood-brain-search` kernel #2 (`295 KB` arm64, `66.47 ms` over `22 MB` / `307` brain markdown files, graceful Babashka fallback, `bb blood:brain <query>`); live `blood_session_scan` wiring (`tools.clj` definitions + optional-tools, `tool.clj` handlers); `bb heal` ephemeral session pruning (`self_heal.clj` — dry-run report, `:fs/delete` under `--apply`); four Wave 13 unit suites rostered (`346` named / `346` required) |
| v2.105.0 | ADR 0307 | Wave 15 — full `blood-brain-search` surface parity: `/blood brain <query>` (`blood_chat.clj`), Code Mode `search-brain!` (`17` helpers, `blood_codemode.clj`), live `blood_brain_search` optional tool (`tool/blood_schema.clj`, `tool/blood.clj`, `tools.clj`, `tool.clj`), doctor/bench `:include-brain?` probe + `bench-brain-search!` row, **100% fast-unit roster closure** (`bb test-roster`: `359` named / `359` required out of `361` files — only the 2 live subprocess suites `blood-sync-live-test` and `blood-watch-live-test` excluded; `0` ghosts, `0` unparsed), stray root-file cleanup |
| v2.106.0 | ADR 0308 | Change intelligence + factual-drift hardening: code-safe `strip-markdown` (globs/regexes survive), `change-intelligence` data API, `(+N more)` highlight counts, `bb what-changed --max N` / `--json`, `:broken-index-links` + `:version-mismatch` in `audit-docs-drift` and `bb doctor :docs-drift`, brain knowledge sync (`repl-driven-development.md`, `execution-discipline.md`) |

All ADR files `0293`–`0308` live under `docs/adr/`.
