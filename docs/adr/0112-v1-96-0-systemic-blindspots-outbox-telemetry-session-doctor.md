# ADR 0112 — v1.96.0: Systemic Blindspot Sweep — Durable `send-or-enqueue!`, Real Web Context-Budget Telemetry, Bounded `:tool/requests` Persistence & Clean `doctor` Config-Key Parity

- **Status:** Accepted
- **Date:** 2026-12-08
- **Release:** `v1.96.0`
- **Pillar:** Pillar C — Robustness, Reliability & Runtime Self-Healing (systemic blindspot elimination)
- **Benchmark Bar:** OpenCrabs (excluding `AlcaponeCoder` and `hermes-beam` per `AGENTS.md` Rule 20)

## Context & Empirical Audit

Following the `gleamunison` Telegram group incident (`v1.94.0`–`v1.95.0`), we audited the entire codebase for **systemic siblings** of the same four blindspot classes:

| Blindspot Class | Concrete Live Finding | Impact |
|---|---|---|
| **1. Silent Dropped Telegram Notices** | `telegram_intake.clj:719` (auto-resume cap notice), `telegram_lifecycle.clj:476` (boot degraded DM — comment literally said *"via the durable outbox"*!), and `telegram_lifecycle.clj:489` (boot goal recovery announce) all called `delivery/send-message!` directly and swallowed transient timeouts. | Users/operators silently missed critical notices whenever Telegram blipped. |
| **2. Fake/Placeholder Telemetry** | `web_routes.clj:handle-context-budget` (`GET /api/context-budget`) hardcoded `:system "Theseus autonomous coding runtime"`, `:tools "shell, read_file, ..."`, `:history ""`, and `:window-tokens 200000`. | Web Deck's Context Meter showed fake dummy numbers even after `v1.95.0` fixed `core.clj`. |
| **3. Unbounded `:tool/requests` Persistence** | `session.clj` capped `:tool/results` strings (`32 KB`) but left `:tool/requests` completely uncapped — single turns in `topic-161` persisted **`105–125 KB` of raw `:tool/requests`** (e.g., `write_file` bodies), inflating `session.edn` to multi-MB files re-parsed on every turn. | Progressive session I/O drag and disk bloat on long-horizon coding sessions. |
| **4. Boot-Degraded False Alarms** | `doctor.clj:known-config-keys` omitted actively-consumed keys (`:aci/threshold`, `:aci/max-chars`, `:miniapp`, `:context/window-tokens`, `:graceful-max-rounds?`, `:hooks/enabled?`, `:tool-breaker/enabled?`, `:policy/secret-firewall?`, `:rules/enforce?`, `:saver/active?`, `:max-rounds`) and formatted unknown keys with `(name k)` (stripping namespace). | Every single daemon boot emitted `🚨 EILEEN BOOT DEGRADED` over valid keys, training operators to ignore real boot health errors. |

## Rich Hickey Gap Analysis

### Feature Comparison Matrix

| Capability | OpenCrabs | Theseus `v1.95.0` | Theseus `v1.96.0` |
|---|---|---|---|
| Durable outbox fallback on all notice seams | Unified delivery queue | Only `notify-turn-failure!`; 3 other seams dropped on timeout | **Unified `delivery/send-or-enqueue!`** across all 4 notice seams (skips outbox on terminal 4xx) |
| Web Deck `/api/context-budget` | Real session/model budget | Hardcoded 34-char fake `:system` + fake `:tools` string | **Real `tools/active-definitions`, `brain`, `compression/model-context-tokens`, and optional `?session=`** |
| Session `:tool/requests` persistence bound | Bounded turn storage | Uncapped (`125 KB/turn` in `topic-161`) | **Bounded (`4,096` chars per arg string with truncation marker)** |
| Boot health `:config-keys` accuracy | Exact consumed-key set | Permanent false alarm on `:aci/threshold`, `:aci/max-chars` | **Full parity with all consumed config keys + qualified `ns/name` formatting** |

### Benefits & Tradeoffs

| Fix | Benefits | Tradeoffs |
|---|---|---|
| `delivery/send-or-enqueue!` | Single reusable durability primitive; eliminates silent drops on transient Telegram errors while refusing to poison outbox on `:terminal` 4xx errors | None |
| Real `handle-context-budget` | Web Deck Context Meter reflects actual tool schemas, brain context, model window, and active session history | Negligible (`< 1 ms` per HTTP GET via zero-`pr-str` `estimate-tokens`) |
| `session/cap-tool-requests` (`4096` chars) | Cuts `:tool/requests` persistence bloat by 5×–30× on heavy `write_file`/`edit_file` turns without touching in-flight execution | Persisted audit log of a 30 KB `write_file` call shows first 4 KB + truncation marker (actual file lives on disk & in git) |
| `doctor/known-config-keys` parity | Restores clean `[OK]` boot health so real degraded alerts stand out immediately | Must keep `known-config-keys` updated when new top-level config keys are added (already documented in docstring) |

### Complexity vs. Utility Matrix

| Option | Complexity | Utility | Verdict |
|---|---|---|---|
| Ad-hoc per-call-site `try/catch` + `outbox/enqueue!` | Medium (duplicated boilerplate) | Medium | Reject |
| Single `delivery/send-or-enqueue!` + real `handle-context-budget` + `cap-tool-requests` + `known-config-keys` parity | Low (~65 LOC total across 5 modules, zero new deps) | Very High (closes all 4 systemic blindspot classes permanently) | **Adopt** |

## Decision

1. Add `send-or-enqueue!` in `src/bb_agent/telegram_delivery.clj` and wire it into `telegram_intake.clj` (`notify-turn-failure!`, `resume-pending-turn!`) and `telegram_lifecycle.clj` (boot degraded DM & goal recovery announce).
2. Upgrade `handle-context-budget` in `src/bb_agent/web_routes.clj` to compute real 7-slot telemetry from live config, `tools/active-definitions`, `brain/load-brain-context`, `compression/model-context-tokens`, and optional `?session=`.
3. Add `cap-tool-requests` (`4096` chars/arg) in `src/bb_agent/session.clj` inside `append-turn!`.
4. Update `known-config-keys` and qualified key formatting in `src/bb_agent/doctor.clj`.
5. Split new chaos probes into `src/bb_agent/chaos_probes_v196.clj` (`158` → **160 probes**, keeping every chaos module <500 LOC) and cover all 4 classes with Red/Green TDD in `test/bb_agent/v196_systemic_blindspots_sweep_test.clj`.
