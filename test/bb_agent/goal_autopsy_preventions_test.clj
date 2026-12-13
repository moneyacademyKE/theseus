(ns bb-agent.goal-autopsy-preventions-test
  "Red/Green TDD suite for all 5 structural preventions from the
   2026-12-13 goal system autopsy:
   1. git/has-head? + fail-closed rollback! on unborn HEAD
   2. goal-bridge/ensure-git-baseline! (git-first init, numbered attempts, clears stale halt-bundle.edn)
   3. goal_watch.bb total supervision boundary (try/catch around render & finalization + halt-bundle fallback)
   4. bb-agent.goal.health/audit-goals graveyard scanner
   5. doctor/check-goal-health surfacing graveyard anomalies"
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.config :as config]
            [bb-agent.doctor :as doctor]
            [bb-agent.goal.git :as ggit]
            [bb-agent.goal.health :as ghealth]
            [bb-agent.goal-bridge :as gb]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(defn- with-tmp-dir [prefix f]
  (let [d (str (fs/create-temp-dir {:prefix prefix}))]
    (try (f d)
         (finally (fs/delete-tree (fs/path d))))))

;; 1. Fail-closed git/has-head? and rollback! on unborn HEAD

(deftest unborn-head-fails-closed-test
  (testing "unborn git repo (git init, 0 commits) reports has-head? false and rollback! {:ok? false}"
    (with-tmp-dir "theseus-unborn-"
      (fn [dir]
        (p/shell {:dir dir :out :string :err :string} "git" "init" "-q")
        (is (true? (ggit/git-repo? dir)))
        (is (false? (ggit/has-head? dir)))
        (let [res (ggit/rollback! dir "last-good")]
          (is (map? res))
          (is (false? (:ok? res)))
          (is (str/includes? (str/lower-case (:err res)) "unborn")))))))

;; 2. Git-first workspace baseline + numbered attempts + stale halt-bundle cleanup

(deftest ensure-git-baseline-numbered-attempts-and-halt-cleanup-test
  (testing "ensure-git-baseline! creates .git, numbers attempts, and clears stale halt-bundle.edn"
    (with-tmp-dir "theseus-baseline-"
      (fn [ws]
        (fs/create-dirs (fs/path ws "logs"))
        (spit (str (fs/path ws "project.edn")) "{:goal :ok}\n")
        (spit (str (fs/path ws "logs" "halt-bundle.edn")) "{:halt :stale}\n")
        (let [r1 (gb/ensure-git-baseline! ws)]
          (is (= 1 (:attempt r1)))
          (is (true? (ggit/has-head? ws)))
          (is (not (fs/exists? (fs/path ws "logs" "halt-bundle.edn")))
              "relaunch must clear stale halt-bundle.edn"))
        ;; Second attempt (even with no file edits) succeeds with attempt-2
        (let [r2 (gb/ensure-git-baseline! ws)
              log-out (:out (p/shell {:dir ws :out :string :err :string}
                                     "git" "log" "--format=%s" "-n" "2"))]
          (is (= 2 (:attempt r2)))
          (is (str/includes? log-out "attempt-2"))
          (is (str/includes? log-out "attempt-1")))))))

;; 3. Watcher supervision boundary (scripts/goal_watch.bb)

(deftest goal-watch-total-supervision-boundary-test
  (testing "goal_watch.bb wraps progress rendering and finalization in try/catch Throwable and checks halt-bundle.edn"
    (let [src (slurp "scripts/goal_watch.bb")]
      (is (re-find #"(?s)\(try\s+.*progress/progress-text.*\(catch Throwable" src)
          "progress/progress-text must be wrapped in try/catch Throwable so a render error cannot kill the watcher")
      (is (re-find #"(?s)\(try\s+.*ship-deliverables-and-announce!.*\(catch Throwable" src)
          "ship-deliverables-and-announce! must be wrapped in try/catch Throwable")
      (is (str/includes? src "halt-bundle.edn")
          "final-text must consult logs/halt-bundle.edn so halt records cannot split-brain"))))

;; 4 & 5. Graveyard scanner (goal.health) + doctor integration

(deftest goal-health-graveyard-audit-and-doctor-test
  (testing "audit-goals detects missing-git, watcher-crashes, split-halt, and unlanded-fulfilled"
    (with-tmp-dir "theseus-home-gh-"
      (fn [home]
        (let [goals-root (str (fs/path home "goals"))
              w-nogit (str (fs/path goals-root "ws-nogit"))
              w-crash (str (fs/path goals-root "ws-crash"))
              w-split (str (fs/path goals-root "ws-split"))
              w-clean (str (fs/path goals-root "ws-clean"))]
          ;; ws-nogit: no .git at all
          (fs/create-dirs w-nogit)
          ;; ws-crash: git-backed, but watch.log has an uncaught NPE
          (fs/create-dirs w-crash)
          (gb/ensure-git-baseline! w-crash)
          (spit (str (fs/path w-crash "watch.log"))
                "----- Error -----\nclojure.lang.NullPointerException\n")
          ;; ws-split: git-backed, halt-bundle.edn exists with no HALT in run.log
          (fs/create-dirs (fs/path w-split "logs"))
          (gb/ensure-git-baseline! w-split)
          (spit (str (fs/path w-split "logs" "halt-bundle.edn")) "{:reason :stall}\n")
          (spit (str (fs/path w-split "run.log")) "running...\n")
          ;; ws-clean: git-backed, clean logs
          (fs/create-dirs (fs/path w-clean "logs"))
          (gb/ensure-git-baseline! w-clean)
          (spit (str (fs/path w-clean "run.log")) "GOAL FULFILLED\n")
          (let [rep (ghealth/audit-goals goals-root)]
            (is (= 4 (:total rep)))
            (is (= ["ws-nogit"] (:missing-git rep)))
            (is (= ["ws-crash"] (:watcher-crashes rep)))
            (is (= ["ws-split"] (:split-halt rep))))
          (with-redefs [config/home (constantly home)]
            (let [chk (doctor/check-goal-health)]
              (is (= :warning (:status chk)))
              (is (= :goal-health (:check chk)))
              (is (str/includes? (:message chk) "watcher-crashes=1")))))))))
