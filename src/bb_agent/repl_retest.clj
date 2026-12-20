(ns bb-agent.repl-retest
  "Zero-arg live RDD `,retest` for `repl_eval` (v2.4.0, ADR 0205).

   Reads the most recent workspace/session-scoped test run from
   `state/repl-journal.edn`:
   - When the previous run had failing vars (and `:all?` is not true), narrows
     automatically to `:test/rerun` (`:retest/mode :failing-vars`).
   - Otherwise re-runs the full `:test/selection` (`:retest/mode :last-selection`).
   Always defaults to `:reload? true` so edited source & test namespaces reload
   in-place before running."
  (:require [bb-agent.repl-ops :as repl-ops]))

(defn resolve-retest-target
  "Pure: derive the exact `repl-ops/run-test!` selector map from the most recent
   journaled test `entry`, or nil when no retestable selection exists."
  [entry {:keys [all? reload?]}]
  (when (map? entry)
    (let [rerun (:test/rerun entry)
          selection (:test/selection entry)
          effective-reload (if (some? reload?) (boolean reload?) true)]
      (cond
        (and (not all?) (map? rerun) (or (seq (:vars rerun)) (some? (:var rerun))))
        {:mode :failing-vars
         :from-run-id (:test/run-id entry)
         :selector (-> (dissoc rerun :action)
                       (assoc :reload? effective-reload))}

        (map? selection)
        {:mode :last-selection
         :from-run-id (:test/run-id entry)
         :selector (assoc selection :reload? effective-reload)}

        :else nil))))

(defn retest!
  "Reload and re-run the last failing test vars (or last selection when green
   or `:all? true`) for `scope` (`{:cwd ... :session/id ...}`)."
  [scope opts transport]
  (let [entries (:entries (repl-ops/read-journal {:test-scope scope :limit 1}))
        latest (peek (vec entries))]
    (if-let [{:keys [mode from-run-id selector]} (resolve-retest-target latest opts)]
      (let [res (repl-ops/run-test! (merge selector transport))]
        (cond-> (assoc res :action :retest :retest/mode mode)
          from-run-id (assoc :retest/from-run-id from-run-id)))
      {:ok? false
       :action :retest
       :error "No prior test run in this workspace and session to retest; run action='test' first."})))
