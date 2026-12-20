# ADR 0236 — Pure Data Directives as a House Pattern (`bb-agent.directives`, `v2.35.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 4 — Agent Effectiveness / Architecture (Jido Steal)
- **Benchmark Bar:** OpenCrabs + Jido (`Jido.Agent.Directive`)

## 1. Context

Side-effectful subsystems (`self_heal`, `dream`, `retention`, `orchestrator`, etc.) often interleave *deciding what should happen* with *performing filesystem/network mutations*. That complects policy with I/O, forces duplicated `--dry-run` vs `--apply` branches that drift over time, and makes unit/chaos testing require live side effects.

Elixir's **Jido** framework solves this cleanly with **Directives**: pure decision functions return immutable data descriptions of intended effects (`{:state ... :directives [...]}`), and a thin runtime interpreter validates and executes those directives.

## 2. Decision

1. **Create `src/bb_agent/directives.clj` (zero new dependencies):**
   - A directive is a plain EDN map with a namespace-qualified `:directive/op` keyword (e.g. `{:directive/op :fs/mkdir :path ...}`).
   - `validate-directives` checks every directive in a plan against the handler registry **before** executing any step (fail-closed — zero partial execution on unknown ops).
   - `plan-summary` computes pure dry-run counts by `:directive/op` and target paths.
   - `execute!` runs a validated directive plan in `:dry-run? true` (zero side effects, returns full planned preview) or `:dry-run? false` (sequential execution with per-step `{:idx :op :ok? :ms :result/:error}` receipts and `:stop-on-error? true` default).
   - `default-fs-handlers` provides reusable, `atomic-io`-backed handlers (`:fs/mkdir`, `:fs/write-private`, `:fs/delete`, `:fs/quarantine-and-init`).
2. **Wire live into `src/bb_agent/self_heal.clj`:**
   - Add pure `plan-fs-directives` converting `diagnose` output into `:fs/mkdir`, `:fs/quarantine-and-init`, and `:fs/delete` directives.
   - Return `:directives` on `heal! {:apply? false}` dry-run and execute the exact same plan via `directives/execute!` on `heal! {:apply? true}` (preserving 100% of existing return keys).
3. **Codify as a House Pattern** in `brain/knowledge/code-standards.md` (§14) so all new multi-effect subsystems separate pure `plan-*` decisions from `directives/execute!`.

## 3. Verification Plan
- **Unit suite:** `test/bb_agent/directives_test.clj` (registered in `bb.edn`, `292/292`) covering fail-closed unknown-op validation, zero-side-effect dry-run, real execution + stop-on-error receipts, and `self_heal/heal!` dry-run/apply parity.
- **Chaos probe:** `:directives-engine-validates-dry-runs-executes-and-wires-self-heal` in `src/bb_agent/chaos_probes_v196.clj` (`272/272`).
