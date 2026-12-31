(ns bb-agent.eval-promote
  "Promote real Telegram/CLI session turns into redacted `eval_harness` trajectory fixtures."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.edn :as edn]))

(defn promote-session-turn!
  "Convert a Telegram/CLI session turn into a redacted eval trajectory fixture."
  ([session-id turn-idx] (promote-session-turn! session-id turn-idx nil))
  ([session-id turn-idx out-path]
   (let [sess-file (fs/path (config/home) "state" "sessions" (str session-id ".edn"))]
     (when-not (fs/regular-file? sess-file)
       (throw (ex-info (str "Session file not found: " sess-file) {:session-id session-id})))
     (let [turns (edn/read-string (slurp (str sess-file)))
           idx (long turn-idx)
           turn (when (and (vector? turns) (<= 0 idx) (< idx (count turns)))
                  (nth turns idx))]
       (when-not (map? turn)
         (throw (ex-info (str "Turn index out of range: " idx) {:session-id session-id :turn-idx idx})))
       (let [steps (mapv (fn [r]
                           {:tool (or (:tool/name r) "unknown")
                            :status (:status r)
                            :error? (contains? #{:error :partial} (:status r))
                            :output (if (contains? #{:error :partial} (:status r))
                                      (subs (str (or (:error/message r) "error")) 0
                                            (min 160 (count (str (or (:error/message r) "error")))))
                                      "ok")})
                         (:tool/results turn))
             traj {:id (str session-id "-t" idx)
                   :session-id session-id
                   :turn-index idx
                   :model (:model turn)
                   :turn/ok (:turn/ok turn)
                   :turn/timed-out? (boolean (:turn/timed-out? turn))
                   :turn/progress-halted? (boolean (:turn/progress-halted? turn))
                   :total-tokens (long (or (get-in turn [:usage :total-tokens]) 0))
                   :steps steps}
             target (or out-path
                        (str (fs/path (config/home) "state" "eval" "trajectories"
                                      (str session-id "-t" idx ".edn"))))]
         (fs/create-dirs (fs/parent target))
         (spit target (pr-str traj))
         {:path target :id (:id traj) :steps (count steps)})))))
