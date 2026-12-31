# ADR 0331 — Marrow Introspection, Persistent Session & nREPL Bencode/TCP Bridge (`v2.139.0`)

- **Date:** 2026-12-31
- **Status:** Accepted & Shipped (`v2.139.0`)
- **Context:** After merging Bloodbender's core verbs into Marrow (`v2.138.0`, ADR 0330), three concrete gaps remained for Marrow to operate as a first-class interactive & programmatic REPL inside Theseus and external editors: (1) bidirectional call-graph/discovery verbs (`:apropos`, `:deps`, `:diff`, `:reload`, Marrow `:help`) and multi-line interactive S-expr input, (2) a pooled persistent warm NDJSON session bridge in Theseus Code Mode (`marrow-eval!`), and (3) a real nREPL bencode-over-TCP server so editors and tooling can speak standard nREPL directly to Marrow.

## Decision

Ship a 3-worker parallel Marrow upgrade across `/Users/moe/bloodunison` and `/Users/moe/theseus/theseus`:

1. **Marrow Introspection, Reload & Multi-Line (`/Users/moe/bloodunison` `b4c1da9e`, `565/565` native / `490/490` VM tests):**
   - Added modular `marrow_introspect.blood` (`376` LOC) + `marrow_introspect_tests.blood` (`202` LOC): `:apropos <query>`, `:deps <sym>` (dual of `:callers`), `:diff` (branch vs parent fork diff showing added/modified hashes and escrow delta), `:reload [file]`, trunk `:fork`, full 28-command `:help`, and delimiter-balanced multi-line accumulation (`... ` prompt) in `marrow_run_stdio()`.
2. **Theseus Pooled Warm Marrow Session (`src/bb_agent/blood_marrow_session.clj` + `blood_codemode.clj`):**
   - Persistent warm `bloodunison marrow --json` NDJSON pool (`max-sessions` 4, `300s` idle TTL, per-session lock, `doc!`/`where!`/`callers!`/`xray!`/`load-file!`/`break!`/`fork!`/`back!`/`reset!`) + Code Mode `marrow-eval!`.
   - **Measured warm 50-call latency:** **`0.079 ms` median** (`0.077 ms` min, `0.092 ms` p95 — matching `bb nrepl-server`'s `0.08 ms`).
3. **Zero-Dep nREPL Bencode/TCP Server (`src/bb_agent/blood_marrow_nrepl.clj` + `bb blood:nrepl`):**
   - Speaks standard nREPL bencode over `127.0.0.1:<port>` using built-in `bencode.core` + `java.net.ServerSocket` (zero new deps), writing `.marrow-nrepl-port` and supporting `describe`, `clone`, `eval`, `info`, `load-file`, `completions`, and `close` backed by per-session `bloodunison marrow --json` processes.

## Verification

- `/Users/moe/bloodunison` (`b4c1da9e`): `blood check` OK, `blood test --engine vm` (`490/490`), native `blood test` (`565/565`), `blood build --release` OK, installed `/Users/moe/.local/bin/bloodunison`.
- Theseus: `bb-agent.blood-marrow-session-test` + `blood-marrow-nrepl-test` + `blood-codemode-test` + `test-support-live-test` all green (`0` failures, `0` errors), `bb lint` (`0/0`), `bb test-roster` (`418/418`), `bb doctor` `:docs-drift` `[OK]` (`319` ADRs), `bb certify` **`100/100 (Grade A+)`**.
