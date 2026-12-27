# ADR 0293 — Babashka + Blood Hybrid Adapters: `blood_bankai` & `blood_unison` (`v2.91.0`)

- **Date:** 2026-12-27
- **Status:** Accepted
- **Version:** `v2.91.0`

## Context

Theseus runs on Babashka and could not reach the native Blood toolchain: `bloodbankai` (the Blood task store) and `bloodunison` (the Blood compiler bridge) were reachable only as hand-typed shell argv — no receipts, no bounded timeout, and no way to tell "the binary is absent" from "the command failed". Two properties of the targets shaped the bridge:

1. **Zero new dependencies.** The layer rides on `babashka.process`, `babashka.fs`, `cheshire.core`, `clojure.string`, and `clojure.walk`, all already in `bb.edn` — no npm, no pip, no MCP server, no sidecar process.
2. **Absence is a value, never an exception.** The `bloodbankai` store keys off the working directory (`<cwd>/.bankai/tasks.bdb`) and `init!` is what creates the `.bankai` directory, so the bridge must carry the store's lifecycle, not merely query it — and a missing binary must come back as `{:ok? false :error :binary-missing …}`, distinguishable from a working one.

## Decision

1. Add `src/bb_agent/blood_bankai.clj` (`bb-agent.blood-bankai`): a zero-new-dep Babashka bridge over `/Users/moe/.local/bin/bloodbankai`. The binary path is overridable via `opts :bin` or `$BLOODBANKAI_BIN`; absence yields the graceful `{:ok? false :error :binary-missing}` value; calls are bounded by a `15s` timeout (`15 000 ms`). It supports `init!`, `create!`, `list-tasks` (with `:human?`), `ready`, `show`, `prime`, `pipeline`, `formula-presets`, `snapshot!`, and `branch-list`, and parses both JSON and plain-text output (`parse-output`).
2. Add `src/bb_agent/blood_unison.clj` (`bb-agent.blood-unison`): a zero-new-dep Babashka bridge over `/Users/moe/.local/bin/bloodunison`, overridable via `opts :bin` or `$BLOODUNISON_BIN`, degrading the same way when the binary is absent. Its timeout is a bounded `deref` that destroys the hung process tree (`p/destroy-tree`) rather than leaking it. It supports `version`, `eval-expr`, `type-expr`, `hash-expr`, `format-expr`, `lsp-diag`, `verify`, and `metrics`.
3. Adapters own their argv. Binary resolution precedence is uniform — `opts :bin` > env var > default path — and `available?` checks exists + isFile + canExecute. Each verb's command line is built once by the adapter that owns the wire shape (`create-args`, `list-args`, `ready-args`; `version-args`, `eval-args`, `type-args`, `hash-args`, `format-args`, `lsp-diag-args`, `verify-args`, `metrics-args`), so no caller ever rebuilds a command line.
4. Degradation is uniform and greppable: a timeout surfaces as `:timeout? true` with `:exit 124` on the `bloodbankai` adapter and `:error :timeout` on `bloodunison`; a missing binary is never an exception thrown at the caller.
5. Ship with receipts: `bb-agent.blood-bankai-test` → `9` tests, `87` assertions, `0` failures, `0` errors; `bb-agent.blood-unison-test` → `6` tests, `80` assertions, `0` failures, `0` errors; `bb certify` → `100/100 (Grade A+)`, all 6 gates PASS (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`). Built via a 2-worker parallel `theseus v2.90.0` swarm with zero file collisions; verified live against both native Blood binaries.