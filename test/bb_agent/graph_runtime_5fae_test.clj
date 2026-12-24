(ns bb-agent.graph-runtime-5fae-test
  (:require [bb-agent.graph-runtime :as runtime]
            [bb-agent.tool :as tool]
            [bb-agent.version :as version]
            [clojure.test :refer [deftest is]]))

(deftest real-dispatch
  (binding [runtime/*counts* (atom {})]
    (tool/execute-tool-request {:tool/name "read_file" :tool/args {:path "bb.edn" :revision "private-value"}})
    (let [[row] (runtime/evidence)]
      (is (= :ok (:outcome row)))
      (is (= version/v (:build row)))
      (is (string? (:implementation row)))
      (is (not= "private-value" (:revision row))))))

(deftest separate-outcomes-without-payloads
  (binding [runtime/*counts* (atom {})]
    (let [invoke (partial runtime/invoke! "plan" 'demo/plan)]
      (invoke {:action "status"} (constantly {:status :error :message "private-value"}))
      (is (thrown? Exception (invoke {:action "private-value"} #(throw (ex-info "private-value" {})))))
      (is (= #{[:error "status"] [:threw nil]} (set (map (juxt :outcome :operation) (runtime/evidence)))))
      (is (not (re-find #"private-value" (pr-str @runtime/*counts*))))
      (is (= [2] (map :count (runtime/observations)))))))

(deftest bounded-keys
  (binding [runtime/*counts* (atom {})]
    (dotimes [i 300] (runtime/observe! {:tool (str "t" i)}))
    (runtime/observe! {:tool "t0"})
    (is (= 256 (count (runtime/evidence))))
    (is (= 2 (:count (first (runtime/evidence "t0")))))))
