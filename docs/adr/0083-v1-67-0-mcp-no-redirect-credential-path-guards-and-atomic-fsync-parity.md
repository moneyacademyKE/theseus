# ADR 0083 — MCP No-Redirect SSRF Guard (`mcp_client`), Cloud/CLI Credential Path Protection (`tool.path`) & `write-atomic-file!` `fsync` Parity (`atomic_io`) (`v1.67.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.67.0` (102-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & 2026 Harness Research

2026 agent-harness security audits (Wiz, FastMCP, NCC Group) identified three concrete gaps when inspecting Theseus's live codebase against modern defense-in-depth standards:

1. **HTTP 3xx Redirect SSRF & Header-Leak Parity in `bb-agent.mcp-client`:**
   - `bb-agent.a2a-client` already pins `(http/client {:follow-redirects :never})` so a remote agent cannot bounce a request (with `Authorization` headers) to `127.0.0.1` or `169.254.169.254`.
   - `bb-agent.mcp-client/transport` still used bare `(http/post url (assoc request :throw false))`, which follows HTTP 3xx redirects by default — exposing MCP connections to redirect-based SSRF and `Mcp-Session-Id` / `Authorization` header leakage.
2. **User-Home Cloud & CLI Credential Store Protection in `bb-agent.tool.path`:**
   - `protected-secret-path?` already blocks `~/.aws/credentials`, `~/.netrc`, `~/.gnupg/*`, and `~/.ssh/` private keys across `read_file`, `write_file`, `edit_file`, `document_read`, `search`, and file-export tools.
   - However, common developer credential stores targeted by 2026 indirect prompt injections — `~/.kube/config`, `~/.docker/config.json`, `~/.npmrc`, `~/.pypirc`, `~/.config/gh/hosts.yml`, `~/.config/gcloud/credentials.db`, and `~/.config/gcloud/application_default_credentials.json` — were not yet in the protected set.
3. **Crash-Safe `fsync` Parity in `bb-agent.atomic-io/write-atomic-file!`:**
   - `v1.65.0` added `FileChannel.force(true)` (`fsync`) before `Files/move` to `write-private-file!`, while `write-atomic-file!` (used by `write_file` and `edit_file`) still called `Files/write` without `fsync` and carried a single-line empty catch.

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | Theseus `v1.66.0` | OpenCrabs / 2026 Hardened Harnesses | Gap |
|---|---|---|---|
| MCP HTTP client redirect policy | Default (`:follow-redirects :normal`) | `:follow-redirects :never` + explicit redirect refusal | Add `no-redirect-client` & explicit 3xx refusal in `mcp_client.clj` |
| Cloud/CLI credential store guards (`~/.kube/config`, `~/.docker/config.json`, `~/.npmrc`, `~/.pypirc`, `~/.config/gh/hosts.yml`, `~/.config/gcloud/*`) | Only AWS/SSH/netrc/GnuPG | Blocks all standard developer credential stores across read/write/export | Expand `protected-secret-path?` in `tool/path.clj` |
| `write-atomic-file!` crash durability | Temp file + rename without `fsync` | `FileChannel.force(true)` before atomic rename | Reuse `write-and-fsync!` in `atomic_io.clj` |
| Deterministic chaos coverage | 100 probes | 102+ probes | Add 2 probes → **102 probes** |

### 2.2 Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| `mcp_client` `no-redirect-client` + 3xx refusal | Prevents redirect-based SSRF & `Mcp-Session-Id`/bearer forwarding to internal/metadata hosts; matches `a2a_client`. | Legitimate MCP endpoints that return 301/302 must be configured with their canonical URL (per MCP Streamable HTTP spec). Explicit error `"MCP HTTP redirect refused (status N)"` makes misconfiguration immediately obvious. |
| Expanded `protected-secret-path?` | Protects Kubernetes, Docker, npm, PyPI, GitHub CLI, and GCP ADC credentials across all read/write/search/export tools in one canonical seam. | Scoped strictly to canonical paths under `user.home` so project-local files (e.g. repo `.npmrc` templates) are never falsely blocked. |
| `write-atomic-file!` `fsync` | Eliminates zero-byte source file corruption on power loss during `write_file` / `edit_file` and removes an `empty-catch`. | Sub-millisecond overhead per file write; negligible for interactive coding-agent edits. |

### 2.3 Complexity vs. Utility Matrix

| Option | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `mcp_client` `no-redirect-client` + explicit 3xx error | Trivial (~8 LOC) | High (closes MCP redirect SSRF & token leak) | Very Low | **IMPLEMENT** |
| 2. `tool.path` cloud/CLI credential store guards | Trivial (~12 LOC) | High (protects 7 high-value dev credential files) | Very Low | **IMPLEMENT** |
| 3. `atomic_io/write-atomic-file!` `fsync` parity | Trivial (~8 LOC) | Medium-High (crash-safe `write_file`/`edit_file`) | Very Low | **IMPLEMENT** |
| 4. Blanket block on all dotfiles anywhere in workspace | Low | Medium | High (breaks `.env.example`, `.github/`, `.eslintrc`) | **REJECT** |

---

## 3. Decision & Architecture

1. **`src/bb_agent/mcp_client.clj`:**
   - Add `(def ^:private no-redirect-client (delay (http/client {:follow-redirects :never})))` and pass `:client @no-redirect-client` in `transport`.
   - In `response-message`, return `(failure status (str "MCP HTTP redirect refused (status " status ")"))` when `(<= 300 status 399)`.
2. **`src/bb_agent/tool/path.clj`:**
   - Expand `protected-secret-path?` with canonical `user.home` credential files:
     `~/.kube/config`, `~/.docker/config.json`, `~/.npmrc`, `~/.pypirc`, `~/.config/gh/hosts.yml`, `~/.config/gcloud/credentials.db`, and `~/.config/gcloud/application_default_credentials.json`.
3. **`src/bb_agent/atomic_io.clj`:**
   - Reuse `write-and-fsync!` in `write-atomic-file!` (creating `tmp` via `StandardOpenOption/CREATE_NEW`) and document the best-effort `finally` temp cleanup.
4. **102-Probe Chaos Suite:**
   - Add `:mcp-client-refuses-http-redirects-without-following` and `:protected-secret-path-blocks-kube-docker-gh-gcloud-creds` to `src/bb_agent/chaos_probes_hardening.clj` (total **102** deterministic chaos probes) and update `test/bb_agent/chaos_certification_test.clj`.
