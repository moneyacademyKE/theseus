#!/usr/bin/env bb
;; dispatch_goal.bb — dispatch one goal spec FILE to the goal runner.
;; Standalone sibling of send_document.bb, same reason: the rsi-learn-daily
;; prompt once embedded a bb -e one-liner with three nesting levels of
;; escaped quotes (prompt string -> EDN -> cron -> sh -> bb -e -> slurp),
;; and every layer was a chance to mangle it. A script file has one level
;; of quoting: its own. Wraps goal-bridge/dispatch-spec! (spec guard,
;; authoring lock, DETACHED authoring — the runner supervises from there).
;; Usage: bb scripts/dispatch_goal.bb <spec-path> [chat-id] [thread-id]
;; Defaults come from bb-agent.delivery-target (:goals lane) — config-driven,
;; because the old hardcoded group was deleted and every ack was refused with
;; "chat not found" for ten days while 13 goals sat DELIVERY-BLIND.
;; Exit 0 = dispatched (reply on stdout); 2 = usage/missing file.

(require '[bb-agent.goal-bridge :as gb]
         '[bb-agent.delivery-target :as dt])

(let [[spec-path chat thread] *command-line-args*
      {:keys [chat-id thread-id]} (dt/target :goals)]
  (cond
    (nil? spec-path)
    (do (println "usage: bb scripts/dispatch_goal.bb <spec-path> [chat-id] [thread-id]")
        (System/exit 2))

    (not (.isFile (java.io.File. spec-path)))
    (do (println (str "spec file not found: " spec-path))
        (System/exit 2))

    :else
    (println (gb/dispatch-spec! (slurp spec-path)
                                (parse-long (or chat (str chat-id)))
                                (if thread (parse-long thread) thread-id)))))
