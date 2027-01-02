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

(deftest ruler-counts-rounds-in-compacted-turns
  (testing "a compacted turn keeps :tool/results and drops :tool/requests, yet still counts its rounds"
    (let [{:keys [exit out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--selftest")]
      (is (zero? exit) (str out err))
      (is (str/includes? out "COMPACTED OK") (str out err))))
  (testing "the release-window fitness ruler counts a compacted turn's calls too"
    (let [{:keys [exit out err]} (sh/sh "bb" "scripts/turns_fitness.bb" "--selftest")]
      (is (zero? exit) (str out err))
      (is (str/includes? out "COMPACTED OK") (str out err)))))

(deftest ruler-does-not-rank-stripped-compacted-results
  (testing "a compacted turn's stripped result is :blind (reported), not a ranked seam"
    (let [{:keys [exit out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--selftest")]
      (is (zero? exit) (str out err))
      (is (str/includes? out "BLIND OK")
          "the selftest must prove a stripped compacted result never votes as :shell-failure")))
  (testing "the selftest asserts the :blind class exists in the ruler"
    (let [src (slurp "scripts/turns_objective.bb")]
      (is (str/includes? src ":blind"))
      (is (str/includes? src ":blind-rounds")))))

(deftest ruler-names-the-unclassified-buckets
  (testing "script-shape failures are no longer hidden in :other"
    (let [{:keys [out err]} (sh/sh "bb" "scripts/turns_objective.bb" "--selftest")]
      (is (str/includes? out "SELFTEST OK") (str out err))))
  (testing "the selftest asserts the new buckets exist"
    (let [src (slurp "scripts/turns_objective.bb")]
      (is (str/includes? src ":script-shape"))
      (is (str/includes? src ":shell-failure"))
      (is (str/includes? src ":subs-range"))
      (is (str/includes? src ":arity"))
      (is (str/includes? src ":unresolved-symbol"))
      (is (str/includes? src ":batch-failed"))
      (is (str/includes? src ":timeout"))
      (is (str/includes? src ":stale-read"))
      (is (str/includes? src ":no-op-edit"))
      (is (str/includes? src ":plan-invalid"))
      (is (str/includes? src ":let-shape"))
      (is (str/includes? src ":bit-op"))
      (is (str/includes? src ":no-impl"))
      (is (str/includes? src ":resolve-denied")))))

