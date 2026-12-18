(ns bb-agent.recovered-failure-test
  (:require [bb-agent.recovered-failure :as recovered]
            [clojure.string :as str]
            [clojure.test :refer [deftest is]]))

(deftest fallback-keeps-its-nil-value-and-logs-only-the-operation-and-type
  (let [stderr (java.io.StringWriter.)
        failure (ex-info "private response body" {:detail "private metadata"})]
    (with-redefs-fn {#'recovered/last-reported (atom {})}
      #(binding [*err* stderr]
         (is (nil? (recovered/report! ::read-cache failure)))
         (is (nil? (recovered/report! ::read-cache failure)))
         (is (nil? (recovered/report! ::cleanup failure)))))
    (let [entries (str/split-lines (str stderr))]
      (is (= [(str "Recovered failure: " ::read-cache " clojure.lang.ExceptionInfo")
              (str "Recovered failure: " ::cleanup " clojure.lang.ExceptionInfo")]
             entries)))))
