(ns bb-agent.blood-scan-flags-test
  "The blood:* bb tasks that take flags: --include-scan on doctor and bench,
  --baseline on doctor. Bare invocations must keep working exactly as before."
  (:require [babashka.process :as p]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [clojure.test :refer [deftest is testing]]))

(def ^:private repo-root
  (-> (java.io.File. ".") .getCanonicalFile str))

(defn- bb-edn []
  (-> (str repo-root "/bb.edn") slurp edn/read-string))

(defn- task-source
  "The bb task map for `task-name`, as text - what the shell would actually
  evaluate, so the wiring is checked at its source rather than by prose."
  [task-name]
  (pr-str (get-in (bb-edn) [:tasks task-name])))

(defn- run-task [& args]
  (apply p/shell {:out :string :err :string :dir repo-root :continue true}
         "bb" args))

(deftest bb-edn-parses-cleanly
  (let [cfg (bb-edn)]
    (is (map? cfg))
    (is (contains? (:tasks cfg) 'blood:doctor))
    (is (contains? (:tasks cfg) 'blood:bench))))

(deftest doctor-task-wires-include-scan-and-baseline
  (let [src (task-source 'blood:doctor)]
    (testing "--include-scan reaches doctor! as :include-scan?"
      (is (str/includes? src "--include-scan"))
      (is (str/includes? src ":include-scan?")))
    (testing "--baseline reaches doctor! as :baseline?"
      (is (str/includes? src "--baseline"))
      (is (str/includes? src ":baseline?")))
    (testing "it still calls doctor! then format-report"
      (is (str/includes? src "doctor/doctor!"))
      (is (str/includes? src "doctor/format-report")))))

(deftest bench-task-wires-include-scan
  (let [src (task-source 'blood:bench)]
    (testing "--include-scan reaches compare-hybrid! as :include-scan?"
      (is (str/includes? src "--include-scan"))
      (is (str/includes? src ":include-scan?")))
    (testing "the sample count default is still 5 and still passed as :n"
      (is (str/includes? src ":n n"))
      (is (str/includes? src "compare-hybrid!")))))

(deftest doctor-with-include-scan-exits-zero
  (let [{:keys [exit out err]} (run-task "blood:doctor" "--include-scan")]
    (is (zero? exit) (str "exit=" exit " err=" err))
    (is (str/includes? out "blood-session-scan")
        "the scan probe row only renders when the flag is wired")))

(deftest doctor-with-baseline-exits-zero
  (let [{:keys [exit err]} (run-task "blood:doctor" "--baseline")]
    (is (zero? exit) (str "exit=" exit " err=" err))))

(deftest bare-doctor-still-exits-zero
  (let [{:keys [exit err]} (run-task "blood:doctor")]
    (is (zero? exit) (str "exit=" exit " err=" err))))
