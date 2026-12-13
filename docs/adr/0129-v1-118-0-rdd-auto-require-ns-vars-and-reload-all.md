# ADR 0129 — RDD Zero-Friction Introspection (Auto-Require, `:ns-vars` Ghost-State Detector, `:sample` Live Value) & `:file`/`:all?` Reload (`v1.118.0`)

- **Status:** Accepted
- **Date:** 2026-12-13
- **Pillar:** Pillar 1 — RDD (REPL-Driven Development) + Live Friction Fix
- **Benchmark Bar:** OpenCrabs (plus `clojure-mcp` / Babashka nREPL workflows; `AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)

---

## 1. Live Friction & Empirical RDD Gaps

1. **Live Test Outbox Leak (`test/bb_agent/telegram_flow_test.clj:115-130`):**
   - `async-flow-never-blocks-turn-on-slow-telegram` ran an async worker sleeping 200 ms without isolating `config/home` / `:outbox-root`, leaking a dead-letter `chat 123` into live `/Users/moe/theseus/state/outbox/dead/` during `bb test:bb-agent`.
2. **Real `repl_eval` Friction (`state/rsi/digest.md`: 107 failures / 275 calls = 38.9% failure rate):**
   - **Cold-namespace `inspect` failures (`repl_ops.clj:197-206`):** `inspect {:kind "doc"|"source"|"meta" :target "ns.foo/bar"}` failed with `nil` / `Unable to resolve` whenever `ns.foo` had not been manually `(require 'ns.foo)`d in the nREPL session first.
   - **No ghost-state / namespace-inventory inspection (`repl_ops.clj:189-218`):** `inspect {:kind "dir"}` returned only public symbol names, hiding private vars, atoms, macros, and scratch `def`s that cause REPL-only false-green tests.
   - **No bounded live value/atom sampling:** Inspecting a live atom or `def` required writing boilerplate eval code and risked dumping megabytes into context.
   - **`reload-ns!` lacked `:file` auto-discovery and `:all?` (`:reload-all`) (`repl_ops.clj:85-97`):** `run-test!` already supported `:file`, but `reload` rejected `:file` and had no `:all?` mode for reloading transitive dependencies.

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison vs OpenCrabs & `clojure-mcp` / Babashka nREPL

| Capability | OpenCrabs (Bar) | `clojure-mcp` / nREPL Best Practice | Theseus (Before `v1.118.0`) | Theseus (`v1.118.0` Target) |
|---|---|---|---|---|
| **1-shot `doc`/`source`/`meta` on cold ns** | N/A (Rust) | Auto-requires namespace before resolving | Fails (`nil` / unresolved) unless manually required first | Auto-requires qualifier namespace before `doc`/`source`/`meta`/`sample` |
| **Ghost-state / namespace var inventory** | N/A | Inspect live interned vars & atom state | `:dir` lists public symbol names only | `:ns-vars` returns structured `[{:name :kind :private? :arglists}]` (`:fn`/`:atom`/`:macro`/`:value`) |
| **Bounded live value/atom sampling** | N/A | "Send code, not data" bounded eval | Manual eval snippet | `:sample` resolves var (auto-derefing `IDeref` atoms) clipped to 1,000 chars |
| **File-driven & transitive `:reload-all`** | N/A | Reload modified ns + dependents | `:ns` only, `:reload` only | `reload` accepts `:ns` OR `:file` (via `extract-file-ns`) + `:all? true` (`:reload-all`) |

### Benefits & Tradeoffs

| Change | Benefits | Tradeoffs / Risks | Mitigation |
|---|---|---|---|
| **Auto-`require` on qualified `inspect` targets** | Eliminates cold-ns `doc`/`source`/`meta` misses in 1 round-trip | Slightly longer first call (~5–20 ms) when loading a cold ns | Wrapped in `(try (require 'qns) (catch Exception _ nil))` so invalid/already-loaded ns never breaks resolution |
| **`:ns-vars` & `:sample` inspect kinds** | Exposes ghost-state scratch `def`s and live atom values in 1 ms without context bloat | Could print giant collections if unbounded | `:sample` clips output at 1,000 chars; `:ns-vars` caps at 100 vars and never prints values |
| **`reload-ns!` `:file` & `:all?`** | Parity with `run-test!` `:file` + transitive dependency reload | `:reload-all` is slower than `:reload` | Opt-in `:all? false` default keeps `:reload` millisecond-fast |
| **Isolate `telegram_flow_test.clj` outbox** | Zero test leaks into live `/Users/moe/theseus/state/outbox/dead/` | None | `with-redefs [config/home (constantly tmp)]` + `:outbox-root` |

### Complexity vs Utility Matrix

| Candidate | Implementation Complexity | RDD / Effectiveness Utility | Risk | Verdict |
|---|---|---|---|---|
| Auto-`require` in `repl_ops/inspect!` | Very Low (~10 LOC) | **Very High** (eliminates cold-ns inspect failures) | Zero | **SHIP** |
| `:ns-vars` & `:sample` in `repl_ops/inspect!` | Low (~25 LOC) | **High** (ghost-state visibility + bounded live atom sampling) | Zero | **SHIP** |
| `:file` + `:all?` in `repl_ops/reload-ns!` + `repl.clj` + `tools.clj` | Low (~18 LOC) | **High** (seamless file-driven & transitive reload) | Zero | **SHIP** |
| Fix `telegram_flow_test.clj` outbox isolation | Very Low (~8 LOC) | **High** (stops live dead-letter pollution on every test run) | Zero | **SHIP** |

---

## 3. Actionable Recommendation

Ship the `telegram_flow_test.clj` live-leak fix and all three Pillar 1 RDD upgrades in `v1.118.0`, wired end-to-end through `repl_ops.clj` → `repl.clj` → `tools.clj`, pinned with Red/Green TDD (`test/bb_agent/v1118_rdd_introspection_reload_test.clj`) and 2 deterministic `bb chaos` probes (`192 → 194` probes).
