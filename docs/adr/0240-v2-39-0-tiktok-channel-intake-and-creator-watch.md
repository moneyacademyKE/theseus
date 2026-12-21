# ADR 0240 — v2.39.0 Broadcast-Channel TikTok Intake & Recurring Creator Watch

- **Status:** Accepted
- **Date:** 2026-12-21
- **Release:** `v2.39.0`

## Context
Broadcast channel `-1006088420675` (`tiktok`) needed two cohesive capabilities without breaking ordinary channel chat or existing forum-topic (`#downloader` topic `705`) intake:
1. Posting a TikTok link in the broadcast channel downloads and uploads the playable MP4 directly into that channel and automatically adds the creator to a durable watch list.
2. An hourly schedule checks watched creators' public profiles via `yt-dlp` (zero new `bb.edn` dependencies), quietly baselines new creators on first run, and delivers strictly newer posts into the channel.

## Decision
1. Attach `:resolved-url` in `bb-agent.social-video/with-video!` so short TikTok share links resolve to canonical `/@handle/video/<id>` URLs before creator recording.
2. Extend `bb-agent.telegram-social-video` with `channel-route-path`, `register-channel-route!`, `parse-tiktok-video-url`, `record-watched-creator!`, and `deliver-channel-video!`. Keep ordinary non-TikTok `channel_post` updates in `ordinary`, match `process-job!` and `kick!` against `(active-routes live-cfg)`, and auto-record creators on successful channel delivery.
3. Implement `ops/tiktok-watch/run.clj` reusing `bb-agent.telegram-social-video` + `aio/with-file-lock`, with quiet first-run baselining and `--seed` / `--dry-run` CLI modes.
4. Register channel `-1006088420675` via live Telegram admin/posting preflight and schedule `tiktok-creator-watch` hourly (`0 * * * *`).

## Verification
- `bb lint`: 0 errors, 0 warnings
- `bb test-roster`: 292/292 (0 never-run, 0 ghost)
- `bb anti-slop src/bb_agent/social_video.clj src/bb_agent/telegram_social_video.clj ops/tiktok-watch/run.clj`: 0 findings
- `bb-agent.telegram-social-video-test` + `bb-agent.social-video-test` + `bb test:fast`: 0 failures, 0 errors
- `bb certify`: **100/100 Grade A+**, Certified: YES (`276/276` chaos probes)
