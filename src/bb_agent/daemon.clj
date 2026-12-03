(ns bb-agent.daemon
  (:require [bb-agent.config :as config]
            [bb-agent.schedule :as schedule]
            [bb-agent.self-heal :as self-heal]))

(defn- run-cycle! [cfg]
  (try (self-heal/heal! {:apply? true})
       (catch Throwable t
         (binding [*out* *err*]
           (println (str "[daemon:self-heal] " (.getMessage t))))))
  (count (schedule/run-all-schedules! cfg)))

(defn start! [{:keys [once? max-runs interval-ms]}]
  (let [cfg (config/load-config)
        limit (if once? 1 max-runs)
        interval (or interval-ms 60000)]
    (loop [cycles 0
           runs 0]
      (if (and limit (>= cycles limit))
        {:cycles cycles :runs runs}
        (let [ran (run-cycle! cfg)]
          (when (and (not once?) (or (nil? limit) (< (inc cycles) limit)))
            (Thread/sleep interval))
          (recur (inc cycles) (+ runs ran)))))))
