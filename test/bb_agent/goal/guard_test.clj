(ns bb-agent.goal.guard-test
  "Guards that stop a run from burning time it cannot justify.

  Both come straight out of the 55-workspace post-mortem
  (brain/artifacts/2026-12-13-goal-workspace-postmortem.md)."
  (:require [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]
            [bb-agent.goal.predicates :as predicates]
            [bb-agent.goal.core :as core]
            [bb-agent.goal.git :as git]))

;; --- progress signature: noise must not read as progress -------------------

(deftest progress-sig-ignores-volatile-tokens
  (testing "two runs of the same unchanged state differ only in temp path + pid-ish id + duration"
    (let [before {:focused-tests (str "Running 12 tests in "
                                      "/var/folders/xy/abc123/T/gl-test17971247059788755609"
                                      " (412ms)\nok")}
          after  {:focused-tests (str "Running 12 tests in "
                                      "/var/folders/xy/abc123/T/gl-test17971247059788755610"
                                      " (405ms)\nok")}]
      (is (= (predicates/progress-sig before :focused-tests)
             (predicates/progress-sig after :focused-tests))
          "a runaway that prints a fresh temp path must not look like progress"))))

(deftest progress-sig-still-sees-real-change
  (testing "normalization must not swallow genuine progress"
    (let [twelve {:focused-tests "Running 12 tests in /var/folders/x/T/gl-test17971247059788755609 (412ms)\nok"}
          thirteen {:focused-tests "Running 13 tests in /var/folders/x/T/gl-test17971247059788755609 (412ms)\nFAIL"}]
      (is (not= (predicates/progress-sig twelve :focused-tests)
                (predicates/progress-sig thirteen :focused-tests))))))

(deftest progress-sig-keeps-shape
  (testing "keyword spec yields the normalized value, not a hash"
    (is (= "pass" (predicates/progress-sig {:lint "pass"} :lint))))
  (testing "a plain count is signal, not an id"
    (is (= "count=100000" (predicates/progress-sig {:x "count=100000"} :x)))))

;; --- wall-clock ceiling ----------------------------------------------------

(deftest wall-exceeded-only-when-a-ceiling-exists
  (testing "elapsed past the ceiling halts"
    (is (core/wall-exceeded? {:started-at-ms 0 :now-ms 7200001} 7200000)))
  (testing "under the ceiling does not"
    (is (not (core/wall-exceeded? {:started-at-ms 0 :now-ms 7199999} 7200000))))
  (testing "no ceiling configured means no halt (absence of budget != exhausted budget)"
    (is (not (core/wall-exceeded? {:started-at-ms 0 :now-ms 999999999} nil))))
  (testing "no start time means no halt"
    (is (not (core/wall-exceeded? {:now-ms 999999999} 1000)))))

;; --- rollback actually restores the tree -----------------------------------

(deftest rollback-drops-untracked-act-output
  (let [dir (str (System/getProperty "java.io.tmpdir")
                 "/guard-test-" (System/nanoTime))
        sh! (fn [& args]
              (let [pb (ProcessBuilder. ^java.util.List (vec args))
                    _ (.directory pb (java.io.File. dir))
                    p (.start pb)]
                (.waitFor p)))]
    (.mkdirs (java.io.File. dir))
    (sh! "git" "init" "-q")
    (sh! "git" "config" "user.email" "t@t")
    (sh! "git" "config" "user.name" "t")
    (spit (str dir "/kept.txt") "baseline")
    (sh! "git" "add" ".")
    (sh! "git" "commit" "-qm" "baseline")
    (sh! "git" "tag" "baseline")
    (testing "an act leaves tracked file modified and a new untracked file"
      (spit (str dir "/kept.txt") "damaged")
      (spit (str dir "/act-output.txt") "half-finished"))
    (testing "rollback restores tracked state AND removes untracked output"
      (git/rollback! dir "baseline")
      (is (= "baseline" (str/trim (slurp (str dir "/kept.txt")))))
      (is (not (.exists (java.io.File. (str dir "/act-output.txt"))))
          "reset --hard alone leaves act output behind, so rollback was a no-op"))
    (testing "the runner's own log directory survives the clean"
      (.mkdirs (java.io.File. (str dir "/logs")))
      (spit (str dir "/logs/iter-000.edn") "{}")
      (git/rollback! dir "baseline")
      (is (.exists (java.io.File. (str dir "/logs/iter-000.edn")))))))
