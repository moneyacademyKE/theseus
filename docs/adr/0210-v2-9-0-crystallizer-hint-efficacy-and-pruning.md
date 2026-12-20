# ADR 0210 — v2.9.0: Crystallizer Intervention Efficacy Tracking, Auto-Suppression & Low-Utility Pruning

- **Date:** 2026-12-20
- **Status:** Accepted
- **Pillar:** Pillar 3 — RSI (Recursive Self-Improvement)
- **Benchmark Bar:** OpenCrabs + closed-loop intervention efficacy & pruning harnesses (Rule 20; zero new `bb.edn` deps, Rule 19)

## 1. Empirical Ground Truth

`v1.199.0` (ADR 0200) and `v2.1.0` (ADR 0202) populated `state/crystallized/recipes.edn` with 100 recovery recipes and wired live `:crystallizer/recovery-hint` injection into `autonomy_wiring/post-tool-pipeline`. However, `crystallizer.clj` had **zero intervention efficacy telemetry** — it never measured how often an injected hint was shown (`:hints-shown`) vs. how often the next tool call actually recovered (`:hints-helped`). A noisy or obsolete hint could be injected 50 times with a 0% recovery rate and never be suppressed or pruned.

## 2. Rich Hickey Gap Analysis

| Capability | OpenCrabs / Static Playbooks | Unmeasured Hint Injection (`v2.8.0`) | Theseus `v2.9.0` (`crystallizer.clj`) |
|---|---|---|---|
| **Hint injection on matching error** | None | Always injects if recipe exists | Injects only when unmeasured (`<5` shows) or empirical hit-rate `>= 20%` |
| **Intervention telemetry** | None | Only raw `:wins` (pre-injection) | Tracks `:hints-shown`, `:hints-helped`, and empirical hit-rate per recipe inside `recipes.edn` |
| **Auto-suppression of useless hints** | N/A | None | Automatic (`hints-shown >= 5` and `hit-rate < 0.20` → `lookup-hint` returns `nil`) |
| **CLI audit & pruning** | None | `status` / `backfill` / `sync` / `clear` | Adds `bb crystallize efficacy` & `bb crystallize prune [--dry-run]` |
| **Latency & deps** | 0 ms / 0 deps | <1 ms / 0 deps | <1 ms / 0 deps (zero new state files) |

## 3. Benefits, Tradeoffs & Complexity vs. Utility

| Design Choice | Complexity (1–5) | Utility (1–5) | Benefits | Tradeoffs & Mitigations |
|---|---:|---:|---|---|
| **Track `:hints-shown` / `:hints-helped` in `observe-outcome!`** | 1 | 5 | Closes the empirical RSI loop on every live hint injection; prevents circular self-praise | Slightly more writes to `recipes.edn` only when a matching failure actually triggers a hint (locked via `aio/with-file-lock`) |
| **Auto-suppress below 20% hit-rate after 5 shows** | 1 | 5 | Stops wasting context tokens on ineffective advice immediately without waiting for manual cleanup | Requires `>= 5` shows so 1–2 unlucky turns never prematurely silence a good recipe |
| **`bb crystallize efficacy` & `prune [--dry-run]`** | 1 | 4 | Full operator visibility + deliberate garbage collection of low-utility recipes | Non-destructive `--dry-run` default preview available |

## 4. False-Positive & Latency Risk Check

- **Small-sample guard:** Auto-suppression and pruning both require `>= 5` observed hint injections before judging a recipe ineffective.
- **Backwards compatibility:** Existing recipes in `state/crystallized/recipes.edn` without `:hints-shown` default to `0` (eligible and active until measured).

## 5. Recommendation

Add `hint-effective?`, `record-hint-shown!`, `efficacy-report`, and `prune-low-efficacy!` to `src/bb_agent/crystallizer.clj`, wire `:hints-shown` / `:hints-helped` into `observe-outcome!` and `lookup-hint`, expose `bb crystallize efficacy` and `bb crystallize prune [--dry-run]`, add unit tests in `test/bb_agent/v1199_sensor_crystallizer_test.clj`, and add deterministic chaos probe `:crystallizer-tracks-hint-efficacy-suppresses-and-prunes-useless-hints` (`244/244`).
