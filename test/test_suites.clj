(ns test-suites
  (:require [clojure.test :as t]))

(defn run-suites! [& namespaces]
  (let [{:keys [fail error]} (apply t/run-tests namespaces)]
    (when (pos? (+ fail error))
      (System/exit 1))))
