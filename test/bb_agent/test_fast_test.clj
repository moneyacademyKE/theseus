(ns bb-agent.test-fast-test
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [bb-agent.test-gate :as gate]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(defn- kondo-present? []
  (let [bin (or (System/getenv "KONDO_BIN")
                (when (.exists (java.io.File. "../.tools/bin/clj-kondo"))
                  "../.tools/bin/clj-kondo")
                (when (.exists (java.io.File. "../.tools/bin/clj-kondo.exe"))
                  "../.tools/bin/clj-kondo.exe")
                (some-> (fs/which "clj-kondo") str))]
    (boolean (and bin (.exists (java.io.File. bin))))))

(deftest fast-lane-runs-the-actual-local-gates
  (gate/with-isolated-home
   (fn [home]
     (let [{:keys [exit out err]}
           (process/sh {:continue true
                        :extra-env {"THESEUS_HOME" home "HOME" home "USERPROFILE" home}}
                       "bb" "test:fast")]
       (is (zero? exit) (str out "\n" err))
       (when (kondo-present?)
         (is (str/includes? (str out err) "linting took") "runs the lint gate"))
       (let [lines (set (str/split-lines out))]
         (doseq [suite ["bb-agent.goal.run-tests" "bb-agent.restart-checkpoint-test"
                        "bb-agent.correction-eval-test" "bb-agent.skill-readiness-test"
                        "bb-agent.telegram-docs-test"]]
           (is (contains? lines (str "Testing " suite)) (str "runs " suite)))
         (is (contains? lines "0 failures, 0 errors.") "reports the real test summaries"))))))
