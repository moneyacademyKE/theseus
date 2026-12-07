# ADR 0097 — Single-Pass Sound Prefilters for `policy/scan-secrets`, `security/scan-injection` & `aci/strip-ansi` (`v1.81.0`)

- **Date:** 2026-12-07
- **Status:** Accepted
- **Pillar:** Pillar A — Speed & Hot-Path Profiling (rotating from Pillar D in `v1.80.0`)
- **Benchmark Bar:** OpenCrabs + low-latency local security firewalls (`AlcaponeCoder` and `hermes-beam` excluded per `AGENTS.md` Rule 20)
- **Zero New Dependencies:** Strictly enforced (`bb.edn` unchanged, Rule 19)

---

## 1. Empirical Baseline Profiling (`v1.80.0`)

Profiling the three post-tool text scanners that run on every tool output in every turn (on a 64 KB clean log payload, `n=20`):

| Hot-Path Scanner | Baseline (`v1.80.0`) | Root Cause |
|---|---|---|
| **`policy/scan-secrets` (64 KB clean)** | **`14.829 ms/op`** | Runs 10 separate `re-seq` passes across the full 64 KB string even when no credential prefix exists |
| **`security/scan-injection` (64 KB clean)** | **`9.778 ms/op`** | Runs 8 separate `re-find` passes across the full 64 KB string even when no injection/markup/zero-width marker exists |
| **`aci/strip-ansi` (64 KB clean)** | **`1.816 ms/op`** | Runs 3 `str/replace` passes across the full 64 KB string even when zero ESC (`0x1b`) or C0/DEL control bytes exist |
| **Combined post-tool scan tax (64 KB)** | **`26.423 ms/op`** | Paid on every verbose shell/search/read output |

---

## 2. Rich Hickey Gap Analysis

### Feature Comparison Table

| Scanner | Theseus (`v1.80.0`) | Sound Single-Pass Prefilter (`v1.81.0`) | Correctness Guarantee |
|---|---|---|---|
| **`policy/scan-secrets`** | 10 full-string `re-seq` scans unconditionally | 1 sound alternation prefilter (`sk-\|gh[pousr]_\|AKIA\|[sr]k_(?:live\|test)_\|xox[baprs]-\|-----BEGIN\|eyJ\|AIza\|:AA\|://`); skips all 10 passes on miss | **100% sound superset:** every one of the 10 `secret-detectors` requires one of these exact literal anchors |
| **`security/scan-injection`** | 8 full-string `re-find` scans unconditionally | 1 sound alternation prefilter covering zero-width/Bidi/Tag chars, HTML/MD comments, CSS hidden props, and override/coercion/secrecy verbs; skips all 8 passes on miss | **100% sound superset:** every detector pattern requires at least one prefilter anchor |
| **`aci/strip-ansi`** | 3 full-string `str/replace` passes unconditionally | 1 character-class check (`c0-control-re`, which includes `\x1b` ESC); returns `raw` untouched with zero allocations when clean | **100% sound superset:** every OSC (`\x1b]`), CSI (`\x1b[`), and C0/DEL byte is in `[\x00-\x08\x0b\x0c\x0e-\x1f\x7f]` |

### Benefits & Trade-Offs

| Optimization | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| **Sound prefilters** | Massive speedup on the 99% clean-output common case; zero allocation when clean; zero behavioral change on any matching payload | If a future detector is added to `secret-detectors` or `override-patterns`, its anchor must also exist in the prefilter → pinned by unit tests asserting every detector's true-positive still triggers through the prefilter. |

### Complexity vs. Utility Matrix

| Candidate | Complexity | Speedup Utility | Risk | Decision |
|---|---|---|---|---|
| `policy/scan-secrets` sound prefilter | Trivial (~6 LOC) | **High** | **Zero** (sound superset) | **Ship in `v1.81.0`** |
| `security/scan-injection` sound prefilter | Trivial (~8 LOC) | **High** | **Zero** (sound superset) | **Ship in `v1.81.0`** |
| `aci/strip-ansi` fast-path | Trivial (~4 LOC) | **High (zero-alloc on clean)** | **Zero** (sound superset) | **Ship in `v1.81.0`** |

---

## 3. Verification & Chaos Plan

- **Unit tests (`test/bb_agent/v181_scanner_prefilter_speed_and_parity_test.clj`):**
  1. Soundness parity: every single one of the 10 `policy/scan-secrets` kinds still triggers and redacts identically through the prefilter, while clean text returns `(identical? clean (:redacted res))`.
  2. Soundness parity: every `security/scan-injection` signal (`:zero-width-chars`, `:html-comment`, `:css-hidden`, `:md-comment`, `:instruction-override`, `:system-impersonation`, `:secrecy-directive`, `:tool-coercion`) still triggers identically through the prefilter, while leading-BOM-only and clean text return `{:suspicious? false :signals []}`.
  3. Soundness parity: `aci/strip-ansi` returns `(identical? clean (aci/strip-ansi clean))` on clean text and still strips OSC, CSI, and C0/DEL bytes while preserving `\t`, `\n`, `\r`.
- **Chaos probes (`bb-agent.chaos-probes-v178`, 128 → 130 probes):**
  - `:scanners-prefilter-zero-alloc-clean-and-preserve-all-detections`
  - `:aci-strip-ansi-fast-path-zero-alloc-and-strips-osc-csi-c0`
- **Empirical before/after receipt:** Re-run the exact 64 KB benchmark and record before/after ms/op in `CHANGELOG.md`.
