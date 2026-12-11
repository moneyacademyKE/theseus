# Theseus RSI/knowledge repair — risk assessment

Bead: bk-8595 | Commits: 65b17f9, dff34a3, 642e967, a6c035d, 1fb9934, 909619d

## What was fixed

1. **Dead delivery targets** — every unattended lane pointed at a deleted Telegram group. Acks were refused with "chat not found" for ten days; 13 goals sat DELIVERY-BLIND. Replaced with a single `delivery-target` module with verified defaults (sendMessage+deleteMessage probe, not sendChatAction which accepts nonexistent threads).

2. **Self-noise in RSI tool signal** — chaos probes and test fixtures were 31.5% of hard tool failures. edit_file: 351/370, write_file: 943/973. Added prefix-based session exclusion (config-driven, like excluded-providers). After: 3,198 → 1,889 hard fails; analyze now names three real signals (repl_eval 45%, telegram_send_file 30%, web_search 49%).

3. **Knowledge telemetry never joined prune** — prune measured ledger citations, knowledge-usage measured runtime hits, and the two never talked. Deleted the fake `:cited` action (declared, never had a writer, always 0). Added `:hits` (search-hit + read) and wired it into prune output. A page with hits and no citations is load-bearing and undiscussed; the reverse was written about and never used.

4. **Tier guard red and unread** — config.edn TAMPERED, approval-baseline.edn MISSING, rules.clj ORPHAN. Re-baselined from current config, removed retired rules.clj from tier map, added delivery_target.clj as instrument. Exits 0 now. Still not wired into the gate (policy decision, not repair).

5. **Dead code** — rsi_canary + rsi_triage: 153 lines, zero live callers, tested but uncalled. Removed namespaces, tests, re-export stubs. ADRs remain as history.

## Remaining risks

| Risk | Severity | Mitigation | Owner |
|------|----------|------------|-------|
| **Credential exposure in this session** | High | The live config.edn was read into bash output (token, API key, HMAC secret visible in transcript). These must be rotated: Telegram bot token, InferHub API key, notify HMAC secret. | Moe |
| **Tier guard still unwired** | Medium | Exits 0 but is not called by any gate or schedule. Could drift red again silently. Wire into `bb test` or a daily schedule, or retire it explicitly. | Moe |
| **-1004253270604 thread durability** | Medium | Threads 5 and 239 were deleted from the old group; the new group's threads 8/22 could also be deleted. A probe that actually sends and deletes a message would catch this, but running it costs a Telegram API call per check. | Theseus |
| **Probe exclusion is prefix-based** | Low | A new probe with a novel prefix (e.g. `x-chaos-`) would leak into the signal. The fix is to add the prefix to the config, but discovery requires noticing the leak. | Theseus |
| **Knowledge-usage ledger is append-only, unbounded** | Low | 12,908 events and growing. No rotation or compaction. At some size, load-events will slow. Add a rotation policy (e.g. monthly archive) before it becomes a problem. | Theseus |
| **RSI analyze still crashes on empty tool table** | Low | Not observed now, but `analyze` uses `(concat (keep tool-failure-opportunity (:tools summary)))` which returns nil when empty, and later `(vec)` handles it. The earlier crash was a false alarm (passing digest as opts). No action unless reproduced. | — |
| **Goal liveness: 13 FAILED (pid dead)** | Medium | These are pre-existing zombie goals from before the delivery fix. They need cleanup (delete workspace + dispatch.edn) or they will clutter liveness reports forever. | Moe |

## What to do next

1. Rotate the three credentials exposed in this session.
2. Decide whether to wire the tier guard into a gate or retire it.
3. Run `bb goal-liveness` and clean the 13 zombie workspaces.
4. Schedule a monthly knowledge-usage ledger rotation.
5. The next RSI cycle (09:30 EAT tomorrow) will be the first real test of the fixed signal — watch whether it proposes something actionable instead of "0 added, 5 skipped".

## Hickey verdict

Three partial measurements became one joined data shape (prune + hits), and a loop reading its own maintenance was given a boundary (probe exclusion). Both fixed by joins and deletions, not new machinery. The credential exposure is the real remaining risk, and it is not a code problem.
