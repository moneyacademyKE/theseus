# Social-video runtime module

Owns TikTok/Instagram URL parsing, downloads, subscriptions, watching and
Telegram intake. Implementation lives in `src/bb_agent` here, NOT the main src tree.
The main tree contains stable namespace loaders only.

## Update without rebuilding Theseus

Prerequisite: the running Theseus binary must include the module boundary from
ADR 0248. The first adoption needs one binary release; subsequent compatible
module changes do not. Run from the checkout:

```sh
bb social-video:test
bb lint
bb social-video:install
launchctl kickstart -k gui/$(id -u)/com.theseus.telegram
```

Installation verifies a fresh snapshot before atomically replacing
`$THESEUS_HOME/modules/social-video/current` (default `~/theseus`). Running
processes keep their original snapshot until restarted. Check launchctl service
state and the new startup log after restart; a successful install is NOT proof
that Telegram delivery works. Watch jobs pick up the snapshot on their next run.

The loader prefers the installed `current` snapshot, then this checkout for
development when no snapshot is installed. `THESEUS_SOCIAL_VIDEO_DIR` explicitly selects a module directory for
smoke tests or alternate deployments. An invalid explicit path fails closed.

## Rollback

Keep the previous resolved `current` target before updating. Atomically replace
`current` with a symlink to that retained release, then restart Telegram. Do not
edit release snapshots in place; install a new snapshot instead. Never delete a
snapshot that an active process could still be using.

API version 1 uses existing shared Theseus namespaces. Shared-runtime API changes
may still require a binary release. This is trusted local code, not a plugin
sandbox, and is not a separate network service.
