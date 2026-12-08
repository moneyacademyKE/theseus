(ns bb-agent.v143-schedule-json-heal-test
  "Red/Green TDD tests for v1.43.0 (ADR 0059):
   1. Bounded schedule run-log retention preserving per-schedule cursors + cron grace-minutes
   2. Malformed JSON tool-args auto-healer wired into tool/handle-tool-request"
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.schedule :as schedule]
            [bb-agent.tool :as tool]
            [bb-agent.tool-name-heal :as tnh]
            [clojure.string]
            [clojure.test :refer [deftest is testing]])
  (:import (java.time Instant ZoneId ZonedDateTime)))

(defn- tmp-dir [tag]
  (let [d (str (fs/temp-dir) "/theseus-v143-" tag "-" (random-uuid))]
    (fs/create-dirs d)
    d))

(deftest schedule-run-log-trim-and-cron-grace-window
  (testing "trim-run-log caps total entries while preserving latest cursor for infrequent schedules"
    (let [entries (into [{:schedule/id "monthly-audit" :at "2026-11-01T00:00:00Z" :status :ok}]
                        (for [i (range 25)]
                          {:schedule/id "hourly-job" :at (format "2026-12-01T%02d:00:00Z" (mod i 24)) :status :ok}))
          trimmed (schedule/trim-run-log entries 10)
          ids (set (map :schedule/id trimmed))]
      (is (<= (count trimmed) 11))
      (is (contains? ids "monthly-audit"))
      (is (contains? ids "hourly-job"))))
  (testing "cron-due? with :grace-minutes skips stale missed runs older than grace window"
    (let [utc (ZoneId/of "UTC")
          ;; Daily 09:00 cron; last run 5 days ago; now is 12:30 -> missed 09:00 was 3.5h ago
          last-run (Instant/parse "2026-11-29T09:00:00Z")
          now (ZonedDateTime/of 2026 12 4 12 30 0 0 utc)]
      (is (true? (schedule/cron-due? "0 9 * * *" last-run now)))
      (is (false? (schedule/cron-due? "0 9 * * *" last-run now {:grace-minutes 60})))
      (is (true? (schedule/cron-due? "0 9 * * *" last-run now {:grace-minutes 300}))))))

(deftest malformed-json-tool-args-auto-heal-and-live-dispatch
  (testing "repair-json-args strips markdown fences and trailing commas cleanly"
    (is (= {:path "a.clj" :lines 10}
           (tnh/repair-json-args "```json\n{\"path\": \"a.clj\", \"lines\": 10,}\n```")))
    (is (nil? (tnh/repair-json-args "not json at all"))))
  (testing "tool/handle-tool-request heals stringified fenced/trailing-comma :tool/args live"
    (let [home (tmp-dir "jheal")
          fp (str (fs/path home "hi.txt"))]
      (spit fp "hello world\n")
      (with-redefs [config/home (constantly home)]
        (let [res (tool/handle-tool-request
                   {:tool/name "read_file" :approval/policy :auto-all
                    :tool/args (str "```json\n{\"path\": \"" (clojure.string/replace fp "\\" "/") "\",}\n```")}
                   {:session/id "s-jh" :cwd home})]
          (is (= :ok (:status res)))
          (is (= "hello world\n" (:content res))))))))
