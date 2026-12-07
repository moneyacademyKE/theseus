(ns bb-agent.v191-pending-turn-heartbeat-and-zombie-reaper-test
  "v1.91.0 (ADR 0107) Red/Green TDD tests:
   1. pending-turns/record-start! stamps :owner/pid and :updated/at-ms, and
      record-tool! advances :updated/at-ms as a semantic progress heartbeat.
   2. pending-turns/stale-entries and prune-stale! detect dead :owner/pid and
      silent-hang (:max-idle-ms) zombies while keeping live active turns intact
      and preserving boot auto-resume (recoverable) for dead-PID entries.
   3. self-heal/diagnose reports :stale-pending-turns, heal! {:apply? true}
      prunes them (:pruned-pending-turns), and format-heal-report surfaces them."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [bb-agent.pending-turns :as pt]
            [bb-agent.self-heal :as self-heal]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- tmp-dir [prefix]
  (str (fs/create-temp-dir {:prefix (str "theseus-v191-" prefix "-")})))

(deftest pending-turns-stamps-owner-pid-heartbeat-and-reaps-zombies
  (testing "record-start! stamps :owner/pid + :updated/at-ms; record-tool! advances heartbeat; dead-PID & idle zombies reaped"
    (let [home (tmp-dir "pt")]
      (try
        (with-redefs [config/home (constantly home)]
          (let [rec (pt/record-start! {:session/id "live-1" :channel :telegram :prompt "active"})]
            (is (= (.pid (java.lang.ProcessHandle/current)) (:owner/pid rec)))
            (is (number? (:updated/at-ms rec)))
            (Thread/sleep 5)
            (pt/record-tool! "live-1" {:tool "read_file" :context "a.clj" :ok? true})
            (let [after (pt/get-entry "live-1")]
              (is (>= (:updated/at-ms after) (:started/at-ms after)))))
          ;; Write a dead-PID orphan + a silent-hang zombie directly
          (let [now (System/currentTimeMillis)
                p (str (fs/path home "state" "pending-turns.edn"))
                live-rec (pt/get-entry "live-1")
                dead-rec {:session/id "dead-pid-1" :channel :telegram :prompt "crashed"
                          :owner/pid 99999999 :started/at-ms (- now 60000) :updated/at-ms (- now 60000)
                          :resume-count 0 :tools []}
                idle-rec {:session/id "idle-hang-1" :channel :telegram :prompt "/deck"
                          :owner/pid (.pid (java.lang.ProcessHandle/current))
                          :started/at-ms (- now (* 90 60 1000))
                          :updated/at-ms (- now (* 60 60 1000))
                          :resume-count 0 :tools []}]
            (spit p (pr-str {"live-1" live-rec "dead-pid-1" dead-rec "idle-hang-1" idle-rec}))
            ;; Boot auto-resume (recoverable) STILL sees dead-pid-1!
            (is (some #(= "dead-pid-1" (:session/id %)) (pt/recoverable :telegram {:now-ms now})))
            ;; stale-entries catches BOTH dead-pid-1 and idle-hang-1, NOT live-1
            (is (= #{"dead-pid-1" "idle-hang-1"}
                   (set (pt/stale-entries {:now-ms now :max-idle-ms (* 30 60 1000)}))))
            ;; self-heal/diagnose + heal! {:apply? true} surfaces and reaps both zombies
            (let [diag (self-heal/diagnose {:now-ms now})
                  dry-rep (self-heal/format-heal-report diag)]
              (is (= #{"dead-pid-1" "idle-hang-1"} (set (:stale-pending-turns diag))))
              (is (str/includes? dry-rep "stale-pending-turns=`2`")))
            (let [res (self-heal/heal! {:apply? true :now-ms now})
                  app-rep (self-heal/format-heal-report res)]
              (is (= 2 (:pruned-pending-turns res)))
              (is (str/includes? app-rep "pruned-pending-turns=`2`"))
              (is (some? (pt/get-entry "live-1")) "live active turn must survive")
              (is (nil? (pt/get-entry "dead-pid-1")))
              (is (nil? (pt/get-entry "idle-hang-1"))))))
        (finally
          (fs/delete-tree home))))))
