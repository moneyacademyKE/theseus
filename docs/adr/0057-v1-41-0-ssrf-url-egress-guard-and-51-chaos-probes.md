# ADR 0057 — `v1.41.0`: Deterministic SSRF & URL Egress Guard in `pre-tool-gate` + 51-Probe Chaos Suite

- **Status:** Accepted
- **Date:** 2026-12-04
- **Target Release:** `v1.41.0`
- **Benchmark Bar:** OpenCrabs + 2026 open-source coding agent security harnesses (`@stackone/defender`, `NVIDIA OpenShell`, `Harden.run`) — excluding `AlcaponeCoder` and `hermes-beam` (`AGENTS.md` Rule 20).
- **Dependency Budget:** Zero new `bb.edn` dependencies (`AGENTS.md` Rule 19).

---

## 1. Context & Empirical Findings

Fresh 2026 coding-agent security research highlighted **Server-Side Request Forgery (SSRF)** via web/fetch tools as the #1 follow-on exploit after an indirect prompt injection: an attacker embeds instructions in a public README or issue directing `browser_read` or `a2a_task` to hit cloud metadata (`169.254.169.254`, `metadata.google.internal`), local control-plane APIs (`127.0.0.1`, `localhost`), RFC 1918 internal subnets (`10.0.0.0/8`, `172.16.0.0/12`, `192.168.0.0/16`), or non-HTTP schemes (`file://`, `gopher://`).

Inspecting `src/bb_agent/security.clj` and `src/bb_agent/autonomy_wiring.clj` (`AGENTS.md` Rule 4) confirmed that while Theseus has Unicode smuggling neutralization, data-taint envelopes, and input/output secret firewalls, it had **no deterministic URL scheme + IP/host SSRF guard** inside `pre-tool-gate`.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | OpenCrabs / 2026 Security Harnesses (`OpenShell`, `Harden.run`, `StackOne`) | Theseus `v1.40.0` | Gap & Impact |
|---|---|---|---|
| URL scheme allowlist (`http`/`https` only) | Rejects `file://`, `gopher://`, `javascript:` at tool boundary | No scheme check in `pre-tool-gate` | Injected URLs can probe local files or non-HTTP protocols |
| Cloud metadata & RFC 1918 SSRF guard | Blocks `169.254.169.254`, `metadata.google.internal`, `10/8`, `172.16/12`, `192.168/16`, `127/8`, `::1` | Not enforced in `pre-tool-gate` | Indirect prompt injection can pivot to local services or cloud metadata |
| Opt-in localhost dev preview | Explicit flag/whitelist for intentional `localhost` testing | N/A | Need clean `:ssrf/allow-localhost?` escape hatch for local Web Deck checks |

### 2.2 Benefits & Trade-offs

| Option | Benefits | Trade-offs |
|---|---|---|
| **Pure `java.net.URI` SSRF guard (`security/check-url-ssrf`) wired into `autonomy_wiring/pre-tool-gate`** | 0ms latency, zero DNS side effects in unit/chaos tests, zero new deps, blocks schemes + metadata + private subnets + loopback cleanly with `:allow-localhost?` opt-in | Pure host/IP check does not prevent live DNS rebinding without an egress proxy (noted honestly) |

### 2.3 Complexity vs. Utility Matrix

| Improvement | Complexity (1–5) | Utility (1–5) | Speed (1–5) | Decision |
|---|---:|---:|---:|---|
| `security/check-url-ssrf` + `autonomy_wiring/pre-tool-gate` enforcement | 1 | 5 | 5 | **SHIP in `v1.41.0`** |
| 51-probe deterministic chaos milestone (+2 SSRF probes) | 1 | 5 | 5 | **SHIP in `v1.41.0`** |
| Containerized egress proxy sidecar | 5 | 4 | 1 | **DEFER** (heavy infra dep; violates lightweight single-binary macOS runtime) |

---

## 3. Actionable Architecture & Wiring Plan

1. **`src/bb_agent/security.clj`:** Add pure `check-url-ssrf [url opts]` validating scheme (`http`/`https`), host presence, cloud metadata hostnames/link-local (`169.254.*`, `metadata.google.internal`, `fe80:*`, `fd00:*`), RFC 1918 private IPv4 (`10.*`, `192.168.*`, `172.16–31.*`, `0.0.0.0`), and loopback (`localhost`, `127.*`, `::1`) unless `:allow-localhost? true`.
2. **`src/bb_agent/autonomy_wiring.clj`:** Enforce `security/check-url-ssrf` inside `pre-tool-gate` for `browser_read` and `a2a_task` (checking `:url`, `:endpoint`, `:target_url`), returning `{:blocked? true :source :ssrf-guard ...}` and recording an audit event via `policy/record-audit!`.
3. **`src/bb_agent/chaos_harness.clj` + `test/bb_agent/chaos_certification_test.clj` + `test/bb_agent/v141_ssrf_guard_test.clj`:** Expand chaos suite from 49 to **51 probes** (`:ssrf-guard-blocks-metadata-and-private-ips`, `:pre-tool-gate-blocks-ssrf-browser-read`).
