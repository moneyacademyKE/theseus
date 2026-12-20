# ADR 0226 — v2.25.0: Native OSC 7501 Program Status Protocol Emitter (`osc7501`)

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 4 — Agent Effectiveness (ported from Superlogical / Mitchell Hashimoto's Rex Terminal OSC 7501 open spec; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

When running `theseus` / `bb agent` inside modern terminal multiplexers (Rex, Ghostty, Otty, Contour, Paneflow), terminals had no declarative signal for whether Theseus was working, blocked on approval, finished, or errored.

## 2. Rich Hickey Gap Analysis

| Capability | Rex Terminal (OSC 7501 Spec) | Theseus `v2.24.0` | Theseus `v2.25.0` (`osc7501.clj`) |
|---|---|---|---|
| **Declarative states (`idle`, `working`, `blocked`, `done`, `error`, `clear`)** | Native consumer | None | Pure `encode` + TTY-gated `emit!` |
| **Blocked sub-kinds (`permission`, `question`, `auth`)** | Supported | None | Supported (`:kind`) |
| **Progress (`0..100`) & Base64 UTF-8 `msg`** | Supported | None | Supported (JDK `Base64`, zero deps, bounded `<= 160` chars) |
| **Pipe / non-TTY safety** | Required | N/A | Emits ONLY when `(System/console)` is present or `THESEUS_OSC7501=1` (opt-out via `THESEUS_OSC7501=0`) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Pure `osc7501/encode` + TTY-gated `emit!` wired into `cli_agent.clj`** | 1 | 5 | Zero-dep ~65 LOC module; makes Theseus light up native tab badges, spinners, and Activity Mode push alerts in any OSC-7501 terminal | Emits to `*err*` only on interactive TTY so piped stdout/stderr stays 100% clean |

## 4. False-Positive & Latency Risk Check

- **Pipe safety:** Never emits escape bytes when `(System/console)` is nil (CI, cron, tests, pipes) unless `THESEUS_OSC7501=1` is explicitly set.

## 5. Recommendation

Create `src/bb_agent/osc7501.clj`, wire into `src/bb_agent/cli_agent.clj`, add `test/bb_agent/osc7501_test.clj` (registered in `bb.edn`), and add deterministic chaos probe `:osc7501-encodes-states-base64-msg-and-respects-tty-gate` (`260/260`).
