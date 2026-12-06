# ADR 0087 — Shell Recursive-Perms & Crontab-Persistence Floor (`shell_lexer`) + Sandboxed Artifact CSP Headers (`web_routes`) (`v1.71.0`)

- **Date:** 2026-12-06
- **Status:** Accepted
- **Target Release:** `v1.71.0` (110-Probe Chaos Suite)
- **Benchmark Bar:** OpenCrabs (per `AGENTS.md` Rule 20; excluding `AlcaponeCoder` and `hermes-beam`)
- **Zero New Dependencies:** Confirmed (`bb.edn` unchanged, Rule 19)

---

## 1. Context & 2026 Harness Research

2026 agent-harness security analyses (NCC Group, CodeAnt, NIST) highlighted two remaining hardening edges in Theseus's shell safety floor and Web Deck artifact delivery:

1. **Destructive Root/Home Recursive Permissions & Crontab Persistence (`bb-agent.shell-lexer`):**
   - `shell_lexer/catastrophic-command?` already blocks `rm -rf /`, `dd of=/dev/...`, `mkfs`, destructive `git`, `curl/wget | sh`, `base64 -d | sh`, and reverse shells (`/dev/tcp`, `nc -e`, `socat exec:+tcp:`) across both interactive `shell` turns and headless `recipes`.
   - However, recursive permission destruction (`chmod -R 777 /`, `chmod -R 000 /`, `chown -R nobody /`) and silent persistence/wipe via `crontab` (`crontab -r`, `echo "* * * * * evil" | crontab -`, `sudo crontab /tmp/backdoor`) were not yet blocked at the lexer floor.
2. **Defense-in-Depth Sandboxed CSP on Artifact Downloads (`bb-agent.web-routes`):**
   - `web_routes/handle-artifact` returned a raw HTTP map bypassing `web_http/respond`, so artifact responses lacked `Content-Security-Policy: default-src 'none'; sandbox`, `X-Frame-Options: DENY`, and `Referrer-Policy: no-referrer` (even though `web_artifacts` already downgrades `.html`/`.svg` to `text/plain`).

---

## 2. Rich Hickey Gap Analysis

### 2.1 Feature Set Comparison

| Capability | Theseus `v1.70.0` | OpenCrabs / 2026 Hardened Harnesses | Gap |
|---|---|---|---|
| Recursive root/home `chmod -R 777`/`000` & `chown -R` `/` floor | Not blocked | Blocked deterministically (`:destructive-perms`) while allowing normal project `chmod`/`chown` | Add `dangerous-perms?` in `shell_lexer.clj` |
| `crontab` wipe (`-r`) & persistence install (`\| crontab`, `crontab -`, `crontab <file>`) | Not blocked | Blocked deterministically (`:cron-persistence`) while allowing read-only `crontab -l` | Add `dangerous-crontab?` & pipeline check in `shell_lexer.clj` |
| Web Deck `/api/artifact/<id>` sandboxed CSP & security headers | `Content-Disposition: attachment` + `nosniff` only | Adds `Content-Security-Policy: default-src 'none'; sandbox`, `X-Frame-Options: DENY`, `Referrer-Policy: no-referrer` | Add headers in `web_routes/handle-artifact` |
| Deterministic chaos coverage | 108 probes | 110+ probes | Add 2 probes → **110 probes** |

### 2.2 Benefits & Trade-Offs

| Change | Benefits | Trade-Offs & Mitigations |
|---|---|---|
| `shell_lexer` `:destructive-perms` & `:cron-persistence` | Blocks host-bricking `chmod -R 777 /` / `chown -R ... /` and persistence planting via `crontab` in both interactive turns and recipes (wrapper-unwrapped). | Benign `chmod +x script.sh`, `chmod -R 755 ./dist`, `crontab -l`, and quoted mentions (`echo "crontab -r"`) stay 100% allowed. |
| Sandboxed CSP on `/api/artifact/<id>` | Defense-in-depth against browser MIME/PDF/SVG script execution, framing, and referrer leaks on downloaded artifacts. | Zero impact on legitimate downloads (`Content-Disposition: attachment`). |

### 2.3 Complexity vs. Utility Matrix

| Option | Complexity | Utility | Risk | Verdict |
|---|---|---|---|---|
| 1. `shell_lexer` `dangerous-perms?` + `dangerous-crontab?` | Low (~30 LOC) | High (closes host-bricking perms & cron persistence) | Very Low | **IMPLEMENT** |
| 2. `web_routes/handle-artifact` sandboxed CSP + security headers | Trivial (~4 LOC) | High (completes Web Deck HTTP header parity) | Very Low | **IMPLEMENT** |
| 3. Blanket ban on all `chmod` / `python -c` | Trivial | Medium | High (breaks normal build/test workflows) | **REJECT** |

---

## 3. Decision & Architecture

1. **`src/bb_agent/shell_lexer.clj`:**
   - Add `root-or-home-target?` helper (shared with `dangerous-rm?`) matching `/`, `/*`, `~`, `~/`, `$HOME`, `${HOME}`.
   - Add `dangerous-perms?`: blocks recursive `chmod` (`-R`/`--recursive`) or `chown` (`-R`/`--recursive`) targeting `root-or-home-target?` → `:reason :destructive-perms`.
   - Add `dangerous-crontab?`: blocks `crontab` with `-r` (wipe), `-` (stdin install), or a file path argument (non-flag), plus any pipeline piping into `crontab` → `:reason :cron-persistence`, while allowing `crontab -l`.
2. **`src/bb_agent/web_routes.clj`:**
   - Add `"Content-Security-Policy" "default-src 'none'; sandbox"`, `"X-Frame-Options" "DENY"`, and `"Referrer-Policy" "no-referrer"` to `handle-artifact` responses.
3. **110-Probe Chaos Suite:**
   - Add `:shell-lexer-blocks-root-chmod-chown-and-crontab-persistence` and `:web-artifact-serves-sandboxed-csp-and-security-headers` to `src/bb_agent/chaos_probes_hardening.clj` (total **110** probes) and update `test/bb_agent/chaos_certification_test.clj`.
