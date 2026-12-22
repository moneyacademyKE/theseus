# ADR 0248: Social video as a disk-loaded module

Status: Accepted

## Problem
TikTok/Instagram extractor, intake and watcher changes currently require rebuilding
the complete Theseus executable. Their release cadence is not the agent runtime's.

## Decision
Move five implementation namespaces into `modules/social-video/src`. Keep stable
namespace entrypoints in `src`, loading disk source through one allowlisted loader.
The module manifest declares API version 1. Install immutable snapshots, then
atomically switch `current`. Each process pins one snapshot; restart activates it.
Existing queues, locks, receipts, authorization and deduplication remain unchanged.
Binary builds ship the matching module directory beside the executable, not inside it.

## Deliberately not built
No network service, IPC protocol or second daemon. No in-place hot reload while
uploads run: a restart is a much smaller correctness surface than swapping worker
functions under an active delivery. Changes to shared runtime APIs can still need
a binary release. Module code remains trusted local executable code.

## Verification
`bb social-video:test`; `bb lint`; `bb test:fast`; installer isolation/replacement
replay; binary archive inspection and runtime smoke from outside the checkout.
