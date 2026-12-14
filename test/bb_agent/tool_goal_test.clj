(ns bb-agent.tool-goal-test
  "ADR 0138: `launch_goal` is retired in favor of Plan Engine v2 (`plan`)
   and Beads (`beads_task`) inside normal turns. These tests pin that
   `launch_goal` is never advertised to the LLM and fails closed if called
   directly, without mutating the checkout's `.beads/tasks.edn`."
  (:require [babashka.fs :as fs]
            [bb-agent.tool :as tool]
            [bb-agent.tools :as tools]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(def ^:private checkout-store
  (str (System/getProperty "user.dir") "/.beads/tasks.edn"))

(deftest launch-goal-is-not-advertised-to-the-llm
  (let [names (set (map #(get-in % [:function :name]) tools/definitions))]
    (is (not (contains? names "launch_goal"))
        "retired launch_goal must not be advertised to the LLM")))

(deftest launch-goal-fails-closed-and-redirects-to-plan
  (let [before (when (fs/exists? checkout-store) (slurp checkout-store))
        result (tool/handle-tool-request
                {:tool/name "launch_goal"
                 :tool/args {"spec" "build the thing"}
                 :approval/policy :auto-all}
                {})]
    (is (= :error (:status result)))
    (is (false? (:executed? result)))
    (is (true? (:retired? result)))
    (is (= "plan" (:replacement result)))
    (is (str/includes? (str/lower-case (str (:error/message result))) "retired"))
    (is (= before (when (fs/exists? checkout-store) (slurp checkout-store)))
        "calling retired launch_goal must never touch .beads/tasks.edn")))
