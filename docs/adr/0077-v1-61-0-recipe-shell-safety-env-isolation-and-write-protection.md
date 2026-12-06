# ADR 0077 — Typed Recipe Shell Safety Floor, Secret-Env & Stdin Isolation, Stderr/Timeout Receipts & `.theseus/recipes/*` Write Protection (`v1.61.0`)

- **Status:** Accepted
- **Date:** 2026-12-06
- **Release:** `v1.61.0`
- **Benchmark Bar:** OpenCrabs + 2026 Goose / OpenCode / Claude Code workflow-template security & isolation audits

## Context

2026 recipe/workflow audits (Goose community recipes, OpenCode extensions, Claude Code CI templates) show that parameterized workflow runners become a privilege-escalation bypass whenever they spawn shell steps outside the main tool safety pipeline. Direct inspection of `src/bb_agent/recipes.clj` and `src/bb_agent/tool/path.clj` confirmed four concrete gaps in Theseus's typed recipe runner:

1. **Shell Safety-Floor Bypass (`src/bb_agent/recipes.clj`):**
   `run-shell-step` executed `"sh" "-c" command` directly without consulting `bb-agent.shell-lexer/catastrophic-command?`, allowing a workspace recipe in `.theseus/recipes/*.edn` to run `rm -rf /`, `git reset --hard`, `git push --force`, or `curl ... | sh` while bypassing the safety floor enforced on `shell`.

2. **Daemon Secret-Env Leakage & Open Stdin (`src/bb_agent/recipes.clj`):**
   `run-shell-step` passed neither `:env (tproc/sanitized-shell-env (System/getenv))` nor `:in ""`, making it the last child-process spawner in the tool/autonomy surface that still leaked daemon API keys (`OPENAI_API_KEY`, `ANTHROPIC_API_KEY`, `TELEGRAM_BOT_TOKEN`, `THESEUS_WEB_PASSWORD`) and hung on interactive stdin reads.

3. **Dropped Stderr & Blind Timeouts (`src/bb_agent/recipes.clj`):**
   `run-shell-step` discarded `:err` on both success and failure and returned `:exit nil` with empty output on timeout instead of POSIX `:exit 124` + drained partial `:out`/`:err`.

4. **Unprotected `.theseus/recipes/*` & `<home>/recipes/*` Write Surface (`src/bb_agent/tool/path.clj`):**
   While `protected-write-path?` already guarded `.git/config`, `.git/hooks/*`, `.theseus/hooks.edn`, and `<home>/hooks.edn` (ADR 0070), it did not guard `.theseus/recipes/*` or `<home>/recipes/*` — leaving an indirect prompt-injection path to plant an executable recipe file via `write_file`/`edit_file` and trigger it with `run_recipe`.

## Rich Hickey Gap Analysis

### Feature Comparison

| Capability | OpenCrabs (Bar) | Goose / OpenCode / Claude Code (2026) | Theseus `v1.60.0` | Theseus `v1.61.0` (Target) |
|---|---|---|---|---|
| Recipe shell-step catastrophic command floor | N/A | Pre-execution hook / command guard | Bypassed `shell-lexer` | Enforces `shell-lexer/catastrophic-command?` before spawn |
| Recipe subprocess secret-env scrubbing & `:in ""` | Scoped env | Scrubbed env / non-interactive | Raw `(System/getenv)`, open stdin | `tproc/sanitized-shell-env` + `:in ""` |
| Recipe step `:err` capture & timeout `:exit 124` + partial output | Captured | Structured receipt | Dropped `:err`, `:exit nil` on timeout | `StringWriter` sinks, `:err` preserved, `:exit 124` + `:timed-out? true` |
| Write-guard on `.theseus/recipes/*` & `<home>/recipes/*` | Config-protected | Config/hook write-protected | Only `hooks.edn` & `.git/{config,hooks}` | Protects `.theseus/recipes/*` and `<home>/recipes/*` (incl. symlink ancestors) |

### Complexity vs. Utility Matrix

| Change | Complexity | Utility | Risk / Tradeoff | Verdict |
|---|---|---|---|---|
| Wire `shell-lexer/catastrophic-command?`, `tproc/sanitized-shell-env`, `:in ""`, `StringWriter` sinks, `:err`, and `:exit 124` into `recipes/run-shell-step` | Low (~25 LOC) | High — closes last raw-env/unguarded shell spawn in the autonomy surface | Zero breaking changes to existing recipes; failing steps now show `:err` | **Ship** |
| Add `recipe-config-write-path?` to `tool.path/protected-write-path?` | Very Low (~8 LOC) | High — closes prompt-injected recipe planting via `write_file`/`edit_file` | Matches `.theseus/hooks.edn` protection symmetry | **Ship** |
| Full container sandbox per recipe step | High (Docker/OS dependency) | Medium | Violates zero-dep Babashka-native design (Rule 19) | **Defer** |

## Decision

1. Harden `bb-agent.recipes/run-shell-step`:
   - Reject catastrophic commands via `bb-agent.shell-lexer/catastrophic-command?` before spawning, returning `{:ok? false :blocked? true :error (str "Blocked unsafe recipe command (" (name (:reason v)) ")")}`.
   - Spawn with `:in ""`, `:env (tproc/sanitized-shell-env (System/getenv))`, and `java.io.StringWriter` sinks for `:out` and `:err`.
   - On timeout: `(p/destroy-tree proc)` + `(deref proc 200 nil)`, returning `{:ok? false :timed-out? true :exit 124 :out ... :err ... :error "step timeout"}`.
   - On completion: include `:err (str/trim (.toString err-sw))` alongside `:out` and `:exit` (and propagate `:err`, `:blocked?`, `:timed-out?` onto the step receipt).
2. Add `recipe-config-write-path?` to `bb-agent.tool.path/protected-write-path?` covering `.theseus/recipes/*` and `<home>/recipes/*` (after multi-level symlink ancestor canonicalization).
3. Add Red/Green TDD tests in `test/bb_agent/v161_recipe_safety_and_write_guard_test.clj` and 2 new chaos probes in `src/bb_agent/chaos_probes_ops.clj` (bringing the chaos suite to **90 probes**).

## Consequences

- Zero new `bb.edn` dependencies (Rule 19).
- Every single child-process spawner across `shell`, `browser_cli`, `git_status`, `hooks`, and `recipes` now uniformly enforces secret-env scrubbing and non-interactive stdin/env guards.
- Zero overlap with parallel-session WIP files.
