(ns bb-agent.web-tool-history-test
  (:require [bb-agent.session :as session]
            [bb-agent.tool :as tool]
            [bb-agent.web-data :as web-data]
            [clojure.test :refer [deftest is testing]]))

(deftest tool-history-explains-decisions-without-exposing-payloads
  (let [private "never-publish-this"
        blocked (tool/deny-result {:tool/name "write_file" :tool/args {:path private}}
                                  :secret-firewall {:reason private :rule private})
        turns [{:tool/results [{:tool/name "read_file" :status :ok :output private}
                               blocked
                               {:tool/name "shell" :status :error :error/message private}
                               {:tool/name "web_fetch" :status :denied :denial/source private}]}
               {:tool/results [{:tool/name "git_status" :status :denied}]}]]
    (with-redefs [session/load-turns (fn [_] turns)]
      (let [[a b] (:rows (web-data/transcript "test"))]
        (is (= [{:name "read_file" :ok true :outcome "succeeded"}
                {:name "write_file" :ok false :outcome "blocked"
                 :reason "Credential protection blocked the call."}
                {:name "shell" :ok false :outcome "failed"
                 :reason "The tool returned an error."}
                {:name "web_fetch" :ok false :outcome "blocked"
                 :reason "No recorded reason available."}]
               (:tools a)))
        (testing "an unmatched or legacy denial stays with its own turn"
          (is (= [{:name "git_status" :ok false :outcome "blocked"
                   :reason "No recorded reason available."}]
                 (:tools b))))
        (is (not (.contains (pr-str [a b]) private)))))))
