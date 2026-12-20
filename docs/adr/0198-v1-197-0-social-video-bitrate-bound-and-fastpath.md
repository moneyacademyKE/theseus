# ADR 0198 — Duration-Bounded H.264 Bitrate Cap & Bot API Fast-Path for Social Video (`v1.197.0`)

- **Status:** Accepted
- **Date:** 2026-12-20
- **Pillar:** Pillar 4 — Agent Effectiveness (Live Friction & Head-of-Line Queue Removal)

---

## Context

Live dogfooding on the Telegram downloader topic (`topic 705`, `jobs.edn` messages `1485`–`1491`) revealed a compound defect class:

1. TikTok serves HEVC (`bytevc1`) sources that are compact (`38 MB` for a 6-minute 1080×1920 clip, ~850 kbps).
2. `src/bb_agent/social_video.clj` (`normalize-args`) re-encoded non-H.264 sources with `-c:v libx264 -preset fast -crf 21` and **no `-maxrate` / `-bufsize` cap**, bloating the `38 MB` source **4.1× into a `155 MB` MP4**.
3. That `155 MB` MP4 bypassed the `<= 45 MB` Telegram Bot API `sendVideo` fast-path (`v1.196.1`) and fell onto `theseus-tg-userbot` (MTProto), stalling for **10m 44s+** and head-of-line blocking every queued download behind it (`1486`, `1489`, `1490`, `1491`).

---

## Rich Hickey Gap Analysis

### 1. Feature Comparison

| Capability | Before (`v1.196.1`) | Target (`v1.197.0`) | Gap Impact |
|---|---|---|---|
| **H.264 stream copy (already H.264/yuv420p)** | `-c:v copy` (zero bloat) | Retained unchanged | Already optimal |
| **Non-H.264 (HEVC/VP9/AV1) transcode** | Unbounded `-crf 21` (bloats 38 MB → 155 MB) | `-crf 24` + duration-bounded `-maxrate` / `-bufsize` (`500k`–`3500k`) targeting `<= 42 MB` | Eliminates 4× size bloat; keeps 6-min clips under Bot API 45 MB fast-path |
| **Upload transport (`<= 45 MB`)** | Bot API `sendVideo` fast-path | Same (now hit by long HEVC TikToks too) | Seconds over HTTPS instead of 10+ min over MTProto |
| **Large uploads (`> 45 MB`)** | Size-scaled MTProto timeout (`90s`–`900s`) | Retained unchanged | Safe upper bound without 15-min stalls on small clips |

### 2. Benefits & Trade-offs

| Aspect | Benefit | Trade-off / Risk | Mitigation |
|---|---|---|---|
| **Duration-bounded `-maxrate` (`target-maxrate-kbps`)** | Guarantees transcoded clips fit under Bot API's 45 MB fast-path whenever physically reasonable (`>= 500 kbps`) | Very long videos (>10 min) hit the `500 kbps` floor and may exceed 45 MB | Safely falls through to MTProto `theseus-tg-userbot` with size-scaled timeout |
| **`-crf 24` vs `-crf 21`** | ~35–50% smaller files with virtually indistinguishable mobile playback quality | Slightly lower PSNR on high-motion 1080p60 clips | `-maxrate` cap up to `3500k` preserves crisp quality on short clips |

### 3. Complexity vs Utility Matrix

| Option | Complexity (1–5) | Utility (1–5) | Net Priority | Decision |
|---|---:|---:|---:|---|
| Pure `target-maxrate-kbps` + `-crf 24 -maxrate -bufsize` in `normalize-args` | 1 | 5 | **+4 (Critical)** | **Ship in `v1.197.0`** |
| Two-pass ffmpeg encode | 3 | 3 | **0 (Slow)** | **Reject** (doubles transcode latency) |
| Parallel multi-worker downloader | 3 | 2 | **-1 (Contention)** | **Reject** (userbot session lock is single-writer) |

---

## Decision

1. Add pure `target-maxrate-kbps [duration]` in `src/bb_agent/social_video.clj` targeting `42 MB` total (`500 kbps` floor, `3500 kbps` cap, `2800 kbps` default when duration is nil) and wire `-crf 24 -maxrate <N>k -bufsize <2N>k` into `normalize-args`.
2. Guard with unit tests in `test/bb_agent/social_video_test.clj` and a deterministic chaos probe `:social-video-transcode-bitrate-bounded-under-bot-api-cap` in `src/bb_agent/chaos_probes_hardening.clj`.
3. Empirical receipt: a 365s HEVC TikTok (`source.mkv` `38 MB`) previously bloated to `155 MB` (`10m44s+` MTProto upload); with `target-maxrate-kbps` (`782k` video + `160k` audio), it stays `<= 42 MB` and uploads via Bot API `sendVideo` in seconds.
