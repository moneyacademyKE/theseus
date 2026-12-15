# Theseus

Theseus is a powerful AI agent harness built on Babashka. Inspired by OpenCrabs.

It provides a local, hackable agentic shell with provider calls, configurable tool approvals and fail-closed secret/shell boundaries, verified multi-step work with the Plan Engine, session metadata, usage tracking, scheduler/daemon workflows, a Telegram polling adapter with a durable outbox, and a small rich rendering layer.

## Requirements

- Babashka (`bb`)
- `pod-babashka-go-sqlite3` (`../.pods/pod-babashka-go-sqlite3`) for SQLite-backed memory, usage index, and FTS5 session search
- Optional: `pdftotext` (`poppler`) for PDF attachment ingest

## Quick Start

Zero-config first turn (fake provider answers `pong`):

```sh
bb agent "say pong"
```

Check your setup — doctor is step 2, not a footnote. On a fresh home it tells you exactly what's missing (telegram config, home dir) and what's fine:

```sh
bb doctor
```

Then the local shell:

```sh
bb memory add "Project codename is Theseus"
bb memory search "codename"
bb session current
bb stats
```

## Telegram setup

The product surface. Doctor's `:telegram-config` check requires a `:telegram` map with a non-blank `:token` — everything else is optional.

1. **Get a token** — open [@BotFather](https://t.me/BotFather), send `/newbot`, follow the prompts, copy the token.
2. **Copy the template** — `config.example.edn` is annotated with every key the system reads:

   ```sh
   cp config.example.edn "$THESEUS_HOME/config.edn"   # or ~/theseus/config.edn
   ```

3. **Fill it** — replace `BOTFATHER-TOKEN-HERE` with the token. To restrict who talks to the bot, set `:allowed-chat-ids` / `:allowed-user-ids` (find your ids via [@userinfobot](https://t.me/userinfobot)). To use a real model, point `:provider` at a `:providers` entry and fill its `:api-key`.
4. **Verify** — `bb doctor` should show no errors (`:telegram-config` OK, `:provider-config` OK if you set a real provider).
5. **Run** — `bb telegram poll` (one instance at a time; `state/poller.pid` is the lock). Boot prints `theseus vX.Y.Z booting` plus a per-check health summary; any error is also DMed to `:notify {:chat-id …}` if set.

To use the bot in a forum group, add it to the group and send a task in a topic. The group entry in `:telegram {:groups {…}}` controls which IDs are honored there. See the [Telegram command reference](#telegram-command-reference) for plan controls.

## Commands

- `bb agent [--ask] <prompt>` runs one agent turn (defaults `:cwd` to caller's `user.dir`).
- `bb archetypes` lists the 9 talk-grounded agent archetypes (`bb-agent.archetypes`), read-only flags, and primary lineages.
- `bb repl:eval '<expr>'` evaluates Clojure/Babashka via the persistent managed nREPL (`repl_eval` + structural `clj_edit` inside turns).
- `bb certify` runs the Rich Hickey release-certification scorecard (`zero-new-deps`, `loc-ceiling`, `anti-slop`, `chaos-probes`, `lint`, `test-roster`).
- `bb benchmark` runs the offline exit-0 benchmark harness (`plain-turn`, `memory-recall`, `tool-denial`, `retry-absorb`).
- `bb skill list` lists validated `skills/<name>/SKILL.md` workflows.
- `bb skill run <name> [input...]` runs a skill through the existing agent loop. A skill can declare `requires-bins: cmd, node` and/or `requires-env: SERVICE_TOKEN` in its `SKILL.md` front matter as comma-separated names. Missing executables on the process `PATH` or blank environment variables stop the run before prompt expansion. This doesn't install anything, verify credentials, or grant permissions. Skills without declarations work as before.
- `bb eval correction <fixture.edn> <before.traj.edn> <after.traj.edn>` [checks an explicitly selected correction offline](docs/correction-evals.md).
- `bb skill-economy` renders a claims-vs-reads ledger over goal workspaces and names prune candidates.
- `bb memory add <text>` stores memory.
- `bb memory search <query>` searches memory.
- `bb model set <session-id> <provider> <model>` stores session model selection.
- `bb model current <session-id>` prints effective model selection.
- Telegram `/models` shows routing; `/models default <provider> <provider/model>` changes the default; `/models fallback <provider> <provider/model>` sets one fallback; `/models clear-fallback` removes it. Only Telegram-authorized senders reach the command lane, and every write keeps `config.last-good.edn`.
- `bb session list` lists session metadata.
- `bb session current` prints current session metadata.
- `bb session set-cwd <session-id> <cwd>` updates session working directory.
- `bb schedule add/list/remove/run ...` manages scheduled prompts; scheduled turns run under a constant approver (the cron lane has no human).
- `bb daemon start [--once] [--max-runs n] [--interval-ms n]` runs schedules.
- `bb telegram poll` runs the long-polling service (one instance at a time — `state/poller.pid` lock). `bb telegram poll-once` polls once. Replies use bounded 429 retry and HTML-to-plain fallback; authorized inbound files persist inertly under `channel_attachments/telegram/`. Every outbound message persists in the outbox before the send attempt.
- `bb stats` prints the ops summary: usage events/tokens, outbox depth + dead letters, goal verdict counts.
- `bb doctor` runs health checks (config, provider reachability, writability).
- `bb release vX.Y.Z [--dry-run]` cuts a release: promotes `## Unreleased` in the changelog, bumps `version.clj`, commits and tags. Pushing stays a separate explicit act.
- `bb usage report` summarizes persisted usage events.
- `bb config doctor` validates configuration.
- `bb ui status` prints local status.

### RSI measurements

`bb rsi cycle --dry-run` previews the last two complete EAT days without writing state or proposals. The scheduled cycle saves those aggregate snapshots under `state/rsi/evidence/daily/` and puts the comparison in `state/rsi/digest.md`.

To follow a shipped fix, run `bb rsi track-fix <id> <activation-time-ISO-8601>` using the time it actually started serving traffic, not its commit time. After 24 hours the next cycle compares the 24 hours on either side of that timestamp and saves the result under `state/rsi/evidence/results/`. Missing calls or incomplete evidence are **not measured**. A signature not seen after activation is an observation, not proof the fix caused it.

## Telegram command reference

Send a task as an ordinary message. `/goal <task>` is a compatibility shortcut that sends the task through the normal turn with Plan Engine guidance; it does not launch a detached runner.

| Command | What it does |
| --- | --- |
| `/plan` | Shows the active checklist for this session, or lists resumable plans if there isn't one. |
| `/plan archive` | Lists the ten most recent archived plans. |
| `/plan clear` | Clears this session's checklist; it does not interrupt a running turn. |
| `/models` | Shows the configured model defaults and fallback. |
| `/skills` | Lists available named skills. |

## State

Theseus stores state under `$THESEUS_HOME` when set, otherwise `~/theseus`.

Durable state lives in `state/` (a hygiene gate in `bb-agent.state-hygiene` pins an allowlist; scratch is exiled to `scratch/`):

- `config.edn`
- `state/sessions/*.edn` (tool-result fields capped at 8KB at persistence)
- `state/session-metadata/*.edn`, `state/session-models/`, `state/session-summaries.edn`
- `state/usage.edn`, `state/usage-index.db`
- `state/outbox/` (unsent intents; drained every poll cycle, dead-letters after 5 attempts)
- `state/telegram-offset.edn`, `state/telegram-seen.edn`, `state/telegram-edits/`, `state/telegram-replies/`
- `state/poller.pid` (instance lock — a live foreign pid refuses the boot)
- `state/schedules.edn`, `state/schedule-runs.edn`
- `state/digest.edn`, `state/memory.edn`, `state/memory.sqlite`, `state/search.db`
- `state/approvals.edn`, `state/approvals.edn.lock` (companion lock for cross-process approval serialization)
- `state/a2a-token`, `state/a2a-opencrabs-token`, `state/skill-research/`, `state/subagents.edn`, `state/repl-journal.edn`
- `goals/` (registry `active.edn` + one workspace per goal: spec, config, ledgers, run.log, verdicts)
- `skills/<name>/SKILL.md` (YAML frontmatter plus inert workflow prompt body)
- `channel_attachments/telegram/<chat-id>/[topic-<thread-id>/]` (authorized inbound files, inert bytes)

## Configuration

Minimal fake-provider config is optional because defaults are built in:

```edn
{:provider :fake
 :model "fake-deterministic"
 :session/id "default"}
```

OpenAI-compatible example:

```edn
{:provider :openai-compatible
 :model "gpt-5-mini"
 :providers {:openai-compatible
             {:base-url "https://api.openai.com/v1"
              :api-key "..."}}}
```

Anthropic-compatible example:

```edn
{:provider :anthropic-compatible
 :model "claude-sonnet-4-6"
 :providers {:anthropic-compatible
             {:base-url "https://api.anthropic.com/v1"
              :api-key "..."}}}
```

Approvals and goals:

```edn
{:approval/mode :auto-all        ; substitute for the default :ask — no human checkpoint.
                                 ; Secret-path and dormant-tool boundaries still enforce.
 :max-tool-rounds 200            ; chat-turn tool budget
 :goal {:max-authoring-rounds 200
        :authoring-timeout-ms 480000   ; idle fuse on tool-call emits
        :authoring-ceiling-ms 2700000  ; hard ceiling even with progress
        :max-concurrent 2
        :author-model "..."}}          ; optional: pin authoring to a specific model
```

## Verification

```sh
bb test:bb-agent   # core unit suites
bb test:goal       # goal-runner unit tests
bb test:e2e:all    # full composite (includes boot-load pins, state hygiene, fake-server telegram flows)
```

## Documentation

See `docs/INDEX.md` for active architecture docs, ADRs (`docs/adr/` and historical `docs/babashka-rewrite/adr/`), current audits (`docs/audits/`), and the OpenCrabs gap-analysis ledger (`docs/GAP_ANALYSIS.md`).

## Running as a daemon (launchd)

Theseus runs as its own launchd fleet — no dependency on any other agent
runtime. Process sources live in `ops/launchd/` (installed copies are at
`~/Library/LaunchAgents/`):

| Job | Cadence | What it does |
|---|---|---|
| `com.theseus.telegram` | KeepAlive | The poller: turns, goals, schedules, outbox drain, digest |
| `com.theseus.notify` | KeepAlive | Local notify listener (`bb notify-listen`) |
| `com.theseus.schedule-tick` | every 60s | `bb daemon start --once` — fires due schedules |
| `com.theseus.ai-stock-brief` | hourly at :05 | `bb brief` |
| `com.theseus.watchdog-briefs` | every 60s | Brief-freshness watchdog + one debounced retry |

Every job sets `THESEUS_HOME=/Users/moe/theseus`; without the env var,
Theseus defaults to `~/theseus`, so the variable is an override, not a
lifeline. (The `OPENCRABS_HOME` name was retired 2026-09-27 — it existed
only because Theseus grew out of that tree.)

Reload one after editing its plist:

```sh
launchctl bootout gui/$(id -u)/com.theseus.telegram
launchctl bootstrap gui/$(id -u) ~/Library/LaunchAgents/com.theseus.telegram.plist
```

> **Note:** The Web Deck (`com.theseus.web`, `web/`, Mini App) was retired and deleted in `v1.144.0` ([ADR 0150](docs/adr/0150-v1-144-0-retire-and-delete-webdeck.md)). Telegram and the CLI are the active operator surfaces.

## Releases & rollback

The running version is printed at poller boot (`theseus vX.Y.Z booting`,
first line of `state/telegram-poll.log` after a restart). Tags mark every
release; `git tag` lists them.

Roll back to a known-good release (local service, no push required):

```sh
git checkout v1.0.0
launchctl kickstart -k gui/$(id -u)/com.theseus.telegram
tail -f ~/theseus/state/telegram-poll.log   # watch the boot health lines
```

Durable state (`state/`, `goals/`) is forward-compatible: sessions, the
outbox, the poll offset, and goal workspaces survive any checkout, so a
rollback costs nothing that already happened.
