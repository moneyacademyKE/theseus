(ns bb-agent.tool.goal
  "Retired legacy `launch_goal` tool seam (ADR 0138).
   The detached goal runner is retired in favor of Plan Engine v2 (`plan` tool)
   and the Beads task plane (`beads_task`) inside normal turns. Any direct
   invocation fails closed with an explicit redirect so stale prompts never
   spawn legacy detached goal runs."
  (:require [bb-agent.tool.common :as common]))

(defn- launch-goal [_args]
  (common/error-result
   "launch_goal"
   "Goal runner (`launch_goal`) is retired (ADR 0138). Use the `plan` tool (Plan Engine v2 with verify_cmd, verify_all_cmd, auto-rollback, escalation & auto-resume) and `beads_task` directly in this turn."
   {:executed? false
    :retired? true
    :replacement "plan"}))

(def handlers
  {"launch_goal" launch-goal})
