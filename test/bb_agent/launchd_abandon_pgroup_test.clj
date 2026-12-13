(ns bb-agent.launchd-abandon-pgroup-test
  "Regression guard (2026-12-13): macOS launchd defaults to
   AbandonProcessGroup=false, which SIGKILLs detached goal_launch.bb children
   the instant `bb daemon start --once` (com.theseus.schedule-tick) exits or
   com.theseus.telegram restarts. Both plists MUST declare
   <key>AbandonProcessGroup</key><true/>."
  (:require [clojure.test :refer [deftest is testing]]))

(deftest launchd-plists-abandon-process-group-for-detached-goals-test
  (doseq [plist ["ops/launchd/com.theseus.schedule-tick.plist"
                 "ops/launchd/com.theseus.telegram.plist"]]
    (testing (str plist " declares <key>AbandonProcessGroup</key><true/>")
      (let [xml (slurp plist)]
        (is (boolean (re-find #"<key>AbandonProcessGroup</key>\s*<true\s*/>" xml))
            (str plist " must set AbandonProcessGroup=true so launchd never SIGKILLs detached goal_launch.bb children"))))))
