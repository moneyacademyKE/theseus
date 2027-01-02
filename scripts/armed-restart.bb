#!/usr/bin/env bb
;; armed-restart.bb -- durable armed restart (bd-78cb).
;; Waits until the pending-turns journal no longer names the session,
;; kicks the poller once, then requires a NEW boot line strictly after
;; the pre-kick log line count. Writes a receipt under
;; state/release-witnesses/ and optionally delivers it.
;; Usage: bb scripts/armed-restart.bb --session <pending-id> [--tag <tag>]
;;        [--grace-sec N] [--poll-sec N] [--timeout-sec N]
;;        [--kick <cmd>] [--deliver <cmd>]
(require '[bb-agent.armed-restart :as ar])
(System/exit (ar/-main *command-line-args*))
