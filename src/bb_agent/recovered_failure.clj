(ns bb-agent.recovered-failure
  "Bounded, redacted breadcrumbs for best-effort operations.")

(def ^:private interval-nanos 60000000000)
(defonce ^:private last-reported (atom {}))

(defn report!
  "Report an intentionally recovered exception, then return nil. Operation
   must be a fixed, namespaced keyword: never put user data in it. Messages,
   causes and exception data can contain credentials and are not logged."
  [operation error]
  (let [now (System/nanoTime)
        [before after] (swap-vals! last-reported
                                   (fn [seen]
                                     (let [last-time (get seen operation)]
                                       (if (or (nil? last-time)
                                               (>= (- now last-time) interval-nanos))
                                         (assoc seen operation now)
                                         seen))))]
    (when-not (identical? before after)
      (binding [*out* *err*]
        (println "Recovered failure:" operation (.getName (class error))))))
  nil)
