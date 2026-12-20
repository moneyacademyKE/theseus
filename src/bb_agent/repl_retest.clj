(ns bb-agent.repl-retest
  "Zero-arg live RDD `,retest` for `repl_eval` (v2.4.0, ADR 0205).

   Reads the most recent workspace/session-scoped test run from
   `state/repl-journal.edn`:
   - When the previous run had failing vars (and `:all?` is not true), narrows
     automatically to `:test/rerun` (`:retest/mode :failing-vars`).
   - Otherwise re-runs the full `:test/selection` (`:retest/mode :last-selection`).
   Always defaults to `:reload? true` so edited source & test namespaces reload
   in-place before running."
  (:require [bb-agent.repl-ops :as repl-ops]
            [bb-agent.repl-session :as rs]
            [clojure.edn :as edn]
            [clojure.string :as str]
            [edamame.core :as edamame]))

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

(defn build-bench-code
  "Pure: validate `target` as a single Clojure form via edamame, auto-require
   its qualified head namespace if any, and build a bounded warmup + percentile
   micro-benchmark expression (ADR 0213)."
  [target iterations]
  (when (and (string? target) (not (str/blank? target)))
    (let [parsed (try (edamame/parse-string target {:all true
                                                    :auto-resolve {:current 'user}
                                                    :readers (fn [_] identity)})
                      (catch Exception _e ::parse-error))]
      (when (not= ::parse-error parsed)
        (let [iters (max 1 (min 200 (long (or iterations 25))))
              head (when (and (seq? parsed) (symbol? (first parsed))) (str (first parsed)))
              qns (when (and head (str/includes? head "/")) (first (str/split head #"/" 2)))
              req-pre (if (and qns (repl-ops/valid-sym-str? qns))
                        (str "(try (require '" qns ") (catch Exception _e nil)) ")
                        "")]
          (str "(do " req-pre
               "(let [f (fn [] " target ") "
               "      _ (dotimes [_ 5] (f)) "
               "      deadline (+ (System/nanoTime) 2000000000) "
               "      res (loop [i 0 acc [] last-v nil] "
               "            (if (or (>= i " iters ") (and (pos? i) (> (System/nanoTime) deadline))) "
               "              {:samples acc :val last-v} "
               "              (let [t0 (System/nanoTime) v (f) dt (/ (double (- (System/nanoTime) t0)) 1e6)] "
               "                (recur (inc i) (conj acc dt) v)))) "
               "      xs (vec (sort (:samples res))) "
               "      n (count xs) "
               "      pct (fn [p] (nth xs (min (dec n) (long (Math/floor (* p (dec n))))))) "
               "      rnd (fn [x] (/ (double (Math/round (* (double x) 1000.0))) 1000.0)) "
               "      sv (let [s (pr-str (:val res))] (if (> (count s) 200) (str (subs s 0 200) \"...\") s))] "
               "  (pr-str {:bench/iterations n :bench/min-ms (rnd (first xs)) "
               "           :bench/p50-ms (rnd (pct 0.5)) :bench/p95-ms (rnd (pct 0.95)) "
               "           :bench/mean-ms (rnd (/ (reduce + 0.0 xs) (double n))) "
               "           :bench/max-ms (rnd (peek xs)) :bench/sample-value sv})))"))))))

(defn inspect-bench!
  "Run a bounded live micro-benchmark (`kind=bench`) inside the warm nREPL session."
  [{:keys [target iterations] :as opts}]
  (let [tags {:action :inspect :inspect/kind :bench :inspect/target (some-> target str str/trim)}]
    (if-let [code (build-bench-code target iterations)]
      (let [res (rs/eval-in-session! (assoc opts :code code))
            parsed (when (:ok? res)
                     (try (edn/read-string (edn/read-string (:value res)))
                          (catch Exception e {:decode-error (ex-message e)})))]
        (cond
          (not (:ok? res)) (merge res tags)
          (not (number? (:bench/p50-ms parsed)))
          (merge {:ok? false :error "No readable bench stats returned by nREPL"} tags (select-keys parsed [:decode-error]))
          :else (merge (dissoc res :value) tags parsed)))
      (assoc tags :ok? false :error "inspect bench requires a valid single Clojure expression in :target"))))
