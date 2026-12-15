# Telegram social video downloader

## What happens in the topic

Paste a public YouTube (including Shorts), Instagram reel or post, X/Twitter, or TikTok video link. The opted-in Telegram topic accepts new posts from explicitly configured operators without an @mention or command. The userbot posts each recognized video as an inline, streamable MP4 in that topic. It uses the best available rendition up to 1080p, preserving orientation, frame rate, and source audio. It does not upscale low-resolution downloads. Private, deleted, live, photo-only, or otherwise unavailable posts get a short failure reply where Telegram permits it.

## Local use and activation

The same Babashka pipeline can prepare a file without Telegram:

```sh
bb -m bb-agent.social-video 'https://youtu.be/VIDEO_ID' video.mp4
```

Install `yt-dlp`, `ffmpeg`, `ffprobe`, and a local Deno or Node runtime for YouTube. The pipeline also looks in `/opt/homebrew/bin` when launchd has a narrow `PATH`. Build `ops/tg-userbot` with `cargo build --locked --release` so the installed sidecar supports `upload-video-to-topic`. Existing topic-safe userbot uploads are unchanged. The Bot API bot must be able to see ordinary posts, and the separate MTProto userbot must be a member with permission to post videos.

The route is opt-in; write `$THESEUS_HOME/state/social-video/route.edn` locally with mode `0600`:

```clojure
{:chat-id -1001234567890
 :topic-id 42
 :user-ids [123456789 987654321]
 :publisher-id 987654321 ; optional: Telegram user ID of the uploading userbot
 :since 1797225600} ; replace with current Unix epoch seconds, not milliseconds
```

Use the exact numeric forum group, non-General topic, and already-authorized operator IDs. An existing single `:user-id` still works if `:user-ids` is absent. Keep `:since` unchanged when adding an operator so existing jobs and their deduplication records remain valid. Removing an ID from the route or from the global operator list prevents that sender’s queued work from being uploaded while the ID is absent. Video attachments from `:publisher-id` in the topic (including MP4 documents) are ignored so they don’t start another turn or download. Plain links from that account still work if the account is an opted-in operator. The poller reads this file each cycle. Rename it to `route.disabled.edn` to stop accepting work; restoring the same file also restores queued work. To cancel old queued work when re-enabling, use a new `:since`. The route does not scan history, process edits, or answer other senders. Switching off the route cannot recall a Telegram upload already in progress.

## Failure and duplicate handling

- One serial media worker, no model calls. State is local: a job is recorded before acknowledging the Telegram update. The same link in the same message is not queued twice; a deliberate new post can request it again. Playlists and multi-video carousels are capped at the first item.
- yt-dlp and FFmpeg run with time limits and finite retries. A format or transient network failure gets one alternate format attempt. FFmpeg writes a fast-start MP4 and ffprobe checks H.264, dimensions, and AAC when the source has audio; temporary files are normally deleted after processing. Sources known to exceed three hours are skipped, and outputs over 1.95 GB are not sent.
- The ledger records `:sending` before calling Telegram. A crash or ambiguous send becomes `:unconfirmed`, not an automatic resend. Only a busy session lock can retry without risking a second message. Keep `jobs.edn` when upgrading or restarting; it holds these duplicate-suppression records.
- If a site changes, reproduce the failure with the standalone command, update the extractor or normalization seam in `src/bb_agent/social_video.clj`, and add a focused regression test. Update installed yt-dlp through the normal package process if needed. The running service does not self-update binaries, use browser cookies, or send URLs to a third-party downloader.

## Verification

- `bb test:bb-agent` exited 0: 1,092 tests, 6,435 assertions, no failures or errors. The new tests cover playback fixtures, owner/topic scoping, replay suppression, and the intake path that skips the model. `bb lint` on the changed namespaces and tests reported zero errors and warnings.
- The changed namespaces loaded in a live Babashka REPL. `cargo test --locked` and `cargo build --locked --release` exited 0 from `ops/tg-userbot` (the Rust crate has no unit tests). The Babashka sidecar tests verify the pinned destination and streaming-upload arguments.
- The standalone command fetched real public links from all four platforms. `ffprobe` confirmed H.264/AAC in every sample: YouTube 1920×1080 at 60 fps, Instagram 720×1280, TikTok 540×960, and X up to 1280×720 in the samples checked. The built sidecar authenticated, and the live forum topic was visible to it. No sample was reposted to the group during setup; playback in Telegram itself is not yet a live test result.
