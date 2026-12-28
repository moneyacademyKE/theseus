(ns bb-agent.repl-retest
  "Zero-arg live RDD `,retest` for `repl_eval` (v2.4.0, ADR 0205).

   Reads the most recent workspace/session-scoped test run from
   `state/repl-journal.edn`:
   - When the previous run had failing vars (and `:all?` is not true), narrows
     automatically to `:test/rerun` (`:retest/mode :failing-vars`).
   - Otherwise re-runs the full `:test/selection` (`:retest/mode :last-selection`).
   Always defaults to `:reload? true` so edited source & test namespaces reload
   in-place before running."
  (:require [babashka.fs :as fs]
            [bb-agent.repl-ops :as repl-ops]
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
        (and (not all?) (map? rerun)
             (or (and (sequential? (:vars rerun)) (seq (:vars rerun)))
                 (some? (:var rerun))))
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

(defn- expand-require-spec [prefix spec]
  (cond
    (symbol? spec)
    [{:ns (if prefix (str prefix "." (name spec)) (str spec)) :aliases [] :refers []}]

    (sequential? spec)
    (let [[head & tail] spec]
      (if (and (symbol? head) (seq tail) (every? #(or (symbol? %) (sequential? %)) tail))
        (let [pfx (if prefix (str prefix "." (name head)) (str head))]
          (mapcat #(expand-require-spec pfx %) tail))
        (when (symbol? head)
          (let [full-ns (if prefix (str prefix "." (name head)) (str head))
                pairs (partition 2 tail)
                aliases (vec (keep (fn [[k v]] (when (and (= :as k) (symbol? v)) (name v))) pairs))
                refers (vec (mapcat (fn [[k v]]
                                      (when (and (= :refer k) (sequential? v))
                                        (keep #(when (symbol? %) (name %)) v)))
                                    pairs))]
            [{:ns full-ns :aliases aliases :refers refers}]))))

    :else []))

(defn- extract-ns-info [forms]
  (if-let [ns-form (first (filter #(and (seq? %) (= 'ns (first %))) forms))]
    (let [ns-name (when (symbol? (second ns-form)) (str (second ns-form)))
          req-clauses (filter #(and (seq? %) (= :require (first %))) (drop 2 ns-form))
          specs (mapcat #(mapcat (partial expand-require-spec nil) (rest %)) req-clauses)
          aliases (reduce (fn [m {:keys [ns aliases]}]
                            (reduce #(assoc %1 %2 ns) m aliases))
                          {} specs)
          refers (reduce (fn [m {:keys [ns refers]}]
                           (reduce #(assoc %1 %2 ns) m refers))
                         {} specs)]
      {:ns ns-name :aliases aliases :refers refers})
    {:ns nil :aliases {} :refers {}}))

(defn- collect-symbol-hits [node parent-row target-ns target-sym {:keys [ns aliases refers]} acc]
  (let [row (or (:row (meta node)) parent-row)]
    (cond
      (symbol? node)
      (let [s-ns (namespace node)
            s-name (name node)
            hit? (and (= s-name target-sym)
                      (if s-ns
                        (or (= s-ns target-ns) (= (get aliases s-ns) target-ns))
                        (or (= ns target-ns) (= (get refers s-name) target-ns))))]
        (if hit? (conj acc {:line row :form (str node)}) acc))

      (and (seq? node) (= 'ns (first node)))
      acc

      (and (seq? node)
           (contains? #{'def 'defn 'defn- 'defmacro 'defonce 'defmethod 'defmulti} (first node))
           (symbol? (second node))
           (= (name (second node)) target-sym)
           (= ns target-ns))
      (reduce #(collect-symbol-hits %2 row target-ns target-sym {:ns ns :aliases aliases :refers refers} %1)
              acc (drop 2 node))

      (map? node)
      (reduce-kv (fn [a k v]
                   (-> a
                       (as-> x (collect-symbol-hits k row target-ns target-sym {:ns ns :aliases aliases :refers refers} x))
                       (as-> x (collect-symbol-hits v row target-ns target-sym {:ns ns :aliases aliases :refers refers} x))))
                 acc node)

      (coll? node)
      (reduce #(collect-symbol-hits %2 row target-ns target-sym {:ns ns :aliases aliases :refers refers} %1)
              acc node)

      :else acc)))

(defn- clj-source-files [root]
  (let [dirs (filter fs/directory? [(fs/path root "src") (fs/path root "test")])
        scan-roots (if (seq dirs) dirs [(fs/path root)])]
    (->> scan-roots
         (mapcat #(fs/glob % "**.{clj,cljc,bb}"))
         (remove #(some #{".git" "target" "node_modules"} (map str (fs/components %))))
         (sort-by str)
         vec)))

(defn find-var-callers
  "Pure/FS: scan Clojure files under `cwd` via `edamame` AST, resolving `:as`
   aliases, `:refer` imports, and same-namespace calls while ignoring comments
   and string literals (ADR 0217)."
  [cwd target-ns target-sym {:keys [limit] :or {limit 50}}]
  (let [root (rs/canon-dir cwd)
        cap (max 1 (min 200 (long (or limit 50))))
        files (clj-source-files root)
        {:keys [sites scanned skipped]}
        (reduce (fn [acc f]
                  (let [rel (str (fs/relativize (fs/path root) f))
                        txt (try (slurp (str f)) (catch Exception _e ::read-error))]
                    (cond
                      (= ::read-error txt) (update acc :skipped inc)
                      (not (str/includes? txt target-sym)) (update acc :scanned inc)
                      :else
                      (let [parsed (try (edamame/parse-string-all txt
                                                                  {:all true
                                                                   :auto-resolve {:current 'user}
                                                                   :readers (fn [_] identity)})
                                        (catch Exception _e ::parse-error))]
                        (if (= ::parse-error parsed)
                          (update acc :skipped inc)
                          (let [info (extract-ns-info parsed)
                                hits (reduce #(collect-symbol-hits %2 nil target-ns target-sym info %1) [] parsed)
                                enriched (mapv #(assoc % :file rel :ns (:ns info)) hits)]
                            (-> acc
                                (update :scanned inc)
                                (update :sites into enriched))))))))
                {:sites [] :scanned 0 :skipped 0}
                files)]
    {:callers/target (str target-ns "/" target-sym)
     :callers/count (count sites)
     :callers/files-scanned scanned
     :callers/files-skipped skipped
     :callers/truncated? (> (count sites) cap)
     :callers/sites (vec (take cap sites))}))

(defn inspect-callers!
  "Resolve `ns/sym` (or `:target` + `:ns`) and return symbolic callers across `cwd`."
  [{:keys [target ns cwd limit]}]
  (let [t (some-> target str str/trim)
        tags {:action :inspect :inspect/kind :callers :inspect/target t}
        [tns tsym] (cond
                     (and t (str/includes? t "/")) (str/split t #"/" 2)
                     (and t ns (not (str/blank? (str ns)))) [(str/trim (str ns)) t]
                     :else [nil nil])]
    (if (and (repl-ops/valid-sym-str? tns) (repl-ops/valid-sym-str? tsym))
      (merge {:ok? true} tags (find-var-callers cwd tns tsym {:limit limit}))
      (assoc tags :ok? false :error "inspect callers requires a qualified 'ns/var' :target (or unqualified :target with :ns)"))))

(defn- spec-key [target]
  (when-let [[_ space id] (and (string? target) (re-matches #":?([^:/\s]+)/([^:/\s]+)" (str/trim target)))]
    (when (every? repl-ops/valid-sym-str? [space id])
      (keyword space id))))

(defn- spec-lookup-code [k]
  ;; The spec namespace is data, not a namespace to load.
  (str "(do (require 'clojure.spec.alpha) "
       "(let [k " (pr-str k) " spec (clojure.spec.alpha/get-spec k)] "
       "  (cond-> {:spec/target k :spec/registered? (some? spec)} "
       "    spec (assoc :spec/value (clojure.spec.alpha/describe spec)))))"))

(defn- spec-reply [k raw]
  (try
    (let [m (edn/read-string raw)]
      (if (and (map? m) (= k (:spec/target m))
               (= (:spec/registered? m) (contains? m :spec/value)))
        {:value m}
        {:ok? false :error "Unexpected live spec reply"}))
    (catch Exception e
      {:ok? false :error "Unreadable live spec description" :decode-error (ex-message e)})))

(defn inspect-spec!
  "Describe one registered keyword spec in the caller's live nREPL session."
  [{:keys [target] :as opts}]
  (let [tags {:action :inspect :inspect/kind :spec :inspect/target target}]
    (if-let [k (spec-key target)]
      (let [res (merge (rs/eval-in-session! (assoc opts :code (spec-lookup-code k))) tags)]
        (if (:ok? res)
          (merge (dissoc res :value) (spec-reply k (:value res)))
          res))
      (assoc tags :ok? false :error "inspect spec requires a qualified :namespace/name or namespace/name target"))))

(defn inspect-deps!
  "Inspect workspace `bb.edn` pinned `:deps`, `:pods`, `:paths`, and live
   Babashka/GraalVM runtime versions (Tidewave steal, v2.34.0, ADR 0235)."
  [{:keys [cwd]}]
  (let [root (str (or (not-empty (str/trim (str (or cwd "")))) "."))
        bb-path (fs/path root "bb.edn")
        bb-map (when (fs/regular-file? bb-path)
                 (try (edn/read-string (slurp (str bb-path)))
                      (catch Exception e {:parse-error (ex-message e)})))]
    {:ok? true
     :action :inspect
     :inspect/kind :deps
     :deps/cwd root
     :deps/bb-edn-exists? (boolean (fs/regular-file? bb-path))
     :deps/paths (vec (or (:paths bb-map) []))
     :deps/deps (into (sorted-map) (map (fn [[k v]] [(str k) v]) (:deps bb-map)))
     :deps/pods (into (sorted-map) (map (fn [[k v]] [(str k) v]) (:pods bb-map)))
     :deps/runtime {:babashka (System/getProperty "babashka.version")
                    :java (System/getProperty "java.version")
                    :vm (System/getProperty "java.vm.name")
                    :os (System/getProperty "os.name")
                    :arch (System/getProperty "os.arch")}}))
