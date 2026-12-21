# ADR 0244: Zero-Login Instagram Public Embed Watcher & Preflight Outbound Guard (`v2.43.0`)

- **Status:** Accepted
- **Date:** 2026-12-21
- **Release:** `v2.43.0`

## Context

`src/bb_agent/instagram_watch.clj` previously required an official Meta Instagram Graph API OAuth Bearer token (`instagram-watch.edn`), blocking zero-login auto-updates for the `@rcnairobisouth` Telegram channel (`-1003893041237`). Additionally, `instagram_watch.clj` had two latent issues:
1. `(apply max-key identity instants)` threw `ClassCastException: Instant cannot be cast to Number` whenever a baseline feed had `>= 2` items.
2. `instagram_watch.clj:269` (`sendPhoto`) was not guarded by `preflight/inspect-outbound!`, causing `bb-agent.preflight-test` (`every-real-outbound-site-is-guarded-test` + `outbound-site-count-is-pinned-test`) to fail.

## Decision

1. **Add `:mode :public-embed` to `src/bb_agent/instagram_watch.clj`:**
   - Fetches `https://www.instagram.com/{username}/embed/` via plain `babashka.http-client` (zero login, zero cookies, zero paid APIs, zero new `bb.edn` dependencies).
   - Extracts `contextJSON` using an O(n) linear scanner (`extract-json-string`) to avoid catastrophic regex backtracking, then normalizes `[:context :graphql_media]` (`GraphImage`, `GraphSidecar` carousels, and `GraphVideo` graceful poster fallback + clickable Reel permalink) into the existing `instagram_watch.clj` post shape.
   - Scans the entire 6-item embed slice when filtering against `:seen-ids` and `:watermark` so pinned posts at index 0 never mask newer posts.
   - Fixes baseline watermark computation to `(some->> media (map timestamp) seq sort last str)`.
   - Adds `--public-embed`, `--username`, and `--chat-id` CLI flags to `-main` so the Instagram channel (`-1003893041237`) is explicitly targeted without colliding with TikTok's `channel-route.edn` (`-1006088420675`).
2. **Guard outbound captions with `preflight/inspect-outbound!`** before delivery, and update `test/bb_agent/preflight_test.clj`'s reviewed outbound site pin from `6` → `7`.
3. **Wire live baseline & hourly cron:** Initialized `state/instagram-watch/state.edn` against live `@rcnairobisouth` (`6` baseline posts, `0` backfill spam) and registered `"instagram-rcnairobi-watch"` (`15 * * * *`) in `/Users/moe/theseus/state/schedules.edn`.

## Verification

- `bb lint`: `0 errors, 0 warnings` (`exit=0`)
- `bb test-roster`: `294/294` files registered, `0` never-run, `0` ghost (`exit=0`)
- `bb-agent.instagram-watch-test` + `bb-agent.preflight-test`: `Ran 31 tests containing 189 assertions. 0 failures, 0 errors.` (`exit=0`)
- Live smoke test: `--dry-run` → `{:status :dry-run, :mode :public-embed, :account "rcnairobisouth", :baseline-posts 6, :destination-chat-id -1003893041237}`, baseline init → `:initialized`, follow-up poll → `:ok :new-posts 0`.
- `bb certify`: `100/100 (Grade A+)`, `Certified: YES` (`exit=0`)
