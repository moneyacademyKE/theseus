# ADR 0139: Embedded Single-Binary Telegram Userbot (`grammers` Sidecar + `bb-agent.userbot`, `v1.128.0`)

- **Status:** Accepted
- **Date:** 2026-12-14
- **Release:** `v1.128.0`
- **Gap Analysis:** [theseus-telegram-userbot-gap-analysis-2026-12-14.md](../audits/theseus-telegram-userbot-gap-analysis-2026-12-14.md)

## Context

Theseus's Bot API stack covers 95% of conversational workflows safely (zero ban risk), but Telegram Bot API physically blocks 7 capabilities: enumerating forum topics, reading/searching pre-join history, 2 GB uploads/downloads, listing dialogs/channels, bulk topic→channel operations, channel/admin/invite management, and user-account event streaming.

An empirical Babashka probe confirmed that while Babashka exposes AES-ECB, SHA-1/256, `BigInteger/modPow`, and sockets, implementing MTProto 2.0 + Telegram's 2,000-constructor TL schema natively in Clojure is non-viable due to binary stream desync on layer churn and personal-account ban risk. Meanwhile, Theseus ships as **one standalone executable** (`script/build-binary.sh`: `bb` + appended `.zip` app archive).

## Decision

1. **Minimal Rust `grammers` JSON Sidecar (`ops/tg-userbot/`):**
   - Single stripped release binary (`theseus-tg-userbot`, ~5–8 MB, ~2–3 MB compressed inside the app archive).
   - Strict JSON stdout contract for `whoami`, `dialogs`, `topics`, `history`, `search`, `download`, `upload`, `send`, and `login`.
   - For a non-General forum topic, pass `topic_id` with `upload` or `send`, or run `bb userbot upload-to-topic <chat> <topic_id> <file_path> [caption]` / `bb userbot send-to-topic <chat> <topic_id> <text>`. Distinct sidecar subcommands prevent older builds from silently posting to General. The sidecar checks the topic before sending and reports `message_id`, observed `topic_id`, and `topic_verified`. A returned `message_id` with `topic_verified: false` means the send was acknowledged but the intended route wasn't confirmed; inspect the message before retrying.
   - Credentials loaded strictly from a `0600` file via `THESEUS_USERBOT_CONFIG` (never CLI args); explicit `--session <path>` (never cwd-relative).
   - Binary-compatible with OpenCrabs' existing `grammers` `SqliteSession` (`user_version = 1`), enabling zero-relogin session import.
2. **Single-Binary Self-Extraction (`script/build-binary.sh` + `bb-agent.userbot`):**
   - `script/build-binary.sh` embeds `ops/tg-userbot/target/release/theseus-tg-userbot` at `bin/theseus-tg-userbot` inside the app archive `.zip`.
   - At runtime, `userbot/resolve-binary!` extracts the resource once (cached by SHA-256 in `<home>/state/bin/`, mode `700`).
3. **Babashka Control Plane (`src/bb_agent/userbot.clj`, `< 350 LOC`, zero new `bb.edn` deps):**
   - **Mechanical `FileChannel/.tryLock` session lock:** structurally prevents concurrent MTProto connections and `AUTH_KEY_DUPLICATED` revocations.
   - **3-Tier Approval Policy:** `:read` (safe in normal turns) vs `:mutate` (operator-approved) vs `:destructive` (explicit per-call confirmation, never auto-approved).
   - **Credential Shape Validator & Secret Redactor:** validates `api_id`/`api_hash`/`phone` and scrubs `api_hash` + 2FA secrets from all outputs.
   - **Tool & CLI Surface:** `tg_userbot` tool in `tools.clj`/`tool.clj` and `bb userbot` CLI in `bb.edn`.

## Consequences

- Theseus remains **one standalone executable** (~79 MB) with full MTProto userbot power and zero new `bb.edn` dependencies.
- Ordinary chat stays 100% on Bot API (zero ban risk); MTProto is invoked on demand behind mechanical locking and tiered approvals.
