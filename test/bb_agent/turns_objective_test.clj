(ns bb-agent.turns-objective-test
  "Absence gate for scripts/turns_objective.bb."
  (:require [clojure.java.shell :as sh]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(deftest ruler-exists
  (testing "objective script present"
    (is (pos? (count (slurp "scripts/turns_objective.bb"))))))

(deftest ruler-selftest-passes
  (let [{:keys [exit out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--selftest")]
    (is (zero? exit) (str out err))
    (is (str/includes? out "SELFTEST OK"))))

(deftest ruler-reports-window-metrics
  (let [{:keys [exit out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--window" "50" "--windows" "2")]
    (is (zero? exit) (str out err))
    (is (str/includes? out "rounds/turn"))
    (is (str/includes? out "fitness"))))

(deftest ruler-names-the-unclassified-buckets
  (testing "script-shape failures are no longer hidden in :other"
    (let [{:keys [out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--selftest")]
      (is (str/includes? out "SELFTEST OK") (str out err))))
  (testing "the selftest asserts the new buckets exist"
    (let [src (slurp "scripts/turns_objective.bb")]
      (is (str/includes? src ":script-shape"))
      (is (str/includes? src ":shell-failure")))))

