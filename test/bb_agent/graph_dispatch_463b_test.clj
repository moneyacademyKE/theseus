(ns bb-agent.graph-dispatch-463b-test
  (:require [bb-agent.graph-runtime :as runtime]
            [bb-agent.tool :as tool]
            [clojure.test :refer [deftest is]]))

(deftest actual-dispatch-evidence
  (binding [runtime/*counts* (atom {})]
    (let [req {:tool/name "read_file" :approval/policy :auto-all
               :tool/args {:path "bb.edn" :end_line 1 :implementation "fake/run"
                           :revision "fake"}}]
      (tool/handle-tool-request (assoc req :tool/args-malformed? true) {})
      (tool/handle-tool-request (assoc req :tool/name "unknown_463b") {})
      (is (empty? (runtime/observations)))
      (dotimes [_ 2]
        (is (= :ok (:status (tool/handle-tool-request req {:build-sha "fake"})))))
      (is (= [{:event :tool-dispatched :tool "read_file" :count 2 :revision nil
               :implementation "bb-agent.tool.file-io/read-file!"}]
             (runtime/observations))))))

(deftest special-dispatch-evidence
  (binding [runtime/*counts* (atom {})]
    (tool/handle-tool-request {:tool/name "discover_tools" :approval/policy :auto-all :tool/args {:query "graph"}} {})
    (is (= ["bb-agent.tool/run-discover-tools"]
           (mapv :implementation (runtime/observations))))))
