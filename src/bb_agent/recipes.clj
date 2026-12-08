(ns bb-agent.recipes
  "Typed Automation Recipes & Parameterized Workflow DSL (v1.26.0).

   Evaluates pure-EDN declarative recipes with typed param validation
   (:string/:int/:bool/:enum), injection-safe shell-escaped {{param}}
   interpolation, cycle-guarded nested recipe composition, dry-run planning,
   and checkpointed resumable execution receipts."
  (:require [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.atomic-io :as aio]
            [bb-agent.config :as config]
            [bb-agent.platform :as platform]
            [bb-agent.shell-lexer :as shell-lexer]
            [bb-agent.tool.process :as tproc]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn shell-escape
  "POSIX single-quote escape a scalar string safely for shell interpolation."
  [s]
  (str "'" (str/replace (str s) "'" "'\"'\"'") "'"))

(defn- coerce-param [k {:keys [type choices default required?]} provided]
  (let [raw (if (contains? provided k) (get provided k) default)]
    (cond
      (nil? raw)
      (if required?
        {:error (str "Missing required param :" (name k))}
        {:value nil})

      (= type :int)
      (try {:value (if (integer? raw) (long raw) (Long/parseLong (str/trim (str raw))))}
           (catch Exception e {:error (str "Param :" (name k) " must be :int (" (.getMessage e) ")")}))

      (= type :bool)
      (cond
        (boolean? raw) {:value raw}
        (#{"true" "false"} (str/lower-case (str/trim (str raw))))
        {:value (= "true" (str/lower-case (str/trim (str raw))))}
        :else {:error (str "Param :" (name k) " must be :bool")})

      (= type :enum)
      (let [s (str raw)
            valid (set (map str choices))]
        (if (contains? valid s)
          {:value s}
          {:error (str "Param :" (name k) " must be one of " (pr-str valid))}))

      :else
      {:value (str raw)})))

(defn validate-and-bind-params
  "Validate `provided` against `param-spec` and return `{:ok? :params :errors}`."
  [param-spec provided]
  (let [provided-k (into {} (map (fn [[k v]] [(keyword k) v]) (or provided {})))]
    (reduce-kv
     (fn [acc raw-k spec]
       (let [k (keyword raw-k)
             {:keys [value error]} (coerce-param k spec provided-k)]
         (if error
           (-> acc (assoc :ok? false) (update :errors conj error))
           (assoc-in acc [:params k] value))))
     {:ok? true :params provided-k :errors []}
     (or param-spec {}))))

(defn- interpolate-template [tmpl params param-spec shell?]
  (str/replace
   (str (or tmpl ""))
   #"\{\{([A-Za-z0-9_?-]+)\}\}"
   (fn [[_ raw-k]]
     (let [k (keyword raw-k)
           v (get params k)
           ptype (get-in param-spec [k :type] :string)]
       (cond
         (nil? v) ""
         (and shell? (not (#{:int :bool} ptype))) (shell-escape v)
         :else (str v))))))

(defn plan-recipe
  "Dry-run compile `recipe` with `provided` params without executing steps."
  ([recipe] (plan-recipe recipe {}))
  ([recipe provided]
   (let [spec (:params recipe)
         {:keys [ok? params errors]} (validate-and-bind-params spec provided)]
     (if-not ok?
       {:ok? false :id (:id recipe) :errors errors :steps []}
       (let [steps (mapv (fn [st]
                           (cond-> st
                             (:command st) (assoc :command (interpolate-template (:command st) params spec true))
                             (:text st) (assoc :text (interpolate-template (:text st) params spec false))
                             (:when st) (assoc :when (if (string? (:when st))
                                                       (interpolate-template (:when st) params spec false)
                                                       (:when st)))))
                         (:steps recipe))]
         {:ok? true
          :id (:id recipe)
          :title (:title recipe)
          :params params
          :steps steps})))))

(defn builtin-recipes
  "Curated starter recipes ready for dry-run plan or execution."
  []
  [{:id "release-preflight"
    :title "Release Preflight"
    :description "Run bb lint + test-roster + anti-slop scan before tagging"
    :mode :code
    :params {}
    :steps [{:id "lint" :kind :shell :command "bb lint"}
            {:id "roster" :kind :shell :command "bb test-roster"}
            {:id "slop" :kind :shell :command "bb anti-slop src test"}]}
   {:id "slop-audit"
    :title "Targeted Anti-Slop Audit"
    :description "Run anti-slop scanner over a target directory"
    :mode :review
    :params {:target {:type :string :default "src"}}
    :steps [{:id "scan" :kind :shell :command "bb anti-slop {{target}}"}]}
   {:id "security-sweep"
    :title "Security & Secret Scan"
    :description "Run test-roster + security/policy test suites"
    :mode :review
    :params {}
    :steps [{:id "sec-tests" :kind :shell
             :command "bb -e '(require (quote [clojure.test :as t]) (quote [bb-agent.security-test]) (quote [bb-agent.policy-test])) (let [{:keys [fail error]} (t/run-tests (quote bb-agent.security-test) (quote bb-agent.policy-test))] (when (pos? (+ fail error)) (System/exit 1)))'"}]}
   {:id "health-snapshot"
    :title "Runtime Health Snapshot"
    :description "Summarize runtime doctor health & chaos probes"
    :mode :ask
    :params {}
    :steps [{:id "chaos" :kind :shell :command "bb chaos"}]}])

(defn- read-recipes-dir [dir]
  (when (fs/directory? dir)
    (->> (fs/glob dir "*.edn")
         (keep (fn [f]
                 (try (edn/read-string (slurp (str f)))
                      (catch Exception e
                        (binding [*out* *err*]
                          (println (str "[recipes] malformed " f ": " (.getMessage e))))
                        nil))))
         vec)))

(defn discover-recipes
  "Discover workspace (.theseus/recipes/), global (~/.theseus/recipes/), and built-in recipes."
  ([] (discover-recipes (System/getProperty "user.dir") (str (config/home))))
  ([ws home]
   (let [all (concat (read-recipes-dir (fs/path ws ".theseus" "recipes"))
                     (read-recipes-dir (fs/path home "recipes"))
                     (builtin-recipes))]
     (loop [rem all seen #{} out []]
       (if (empty? rem)
         out
         (let [r (first rem)
               rid (str (:id r))]
           (if (contains? seen rid)
             (recur (rest rem) seen out)
             (recur (rest rem) (conj seen rid) (conj out r)))))))))

(defn- condition-passes? [when-val]
  (cond
    (nil? when-val) true
    (boolean? when-val) when-val
    (string? when-val) (not (#{"" "false" "nil" "0"} (str/lower-case (str/trim when-val))))
    :else true))

(defn- run-shell-step [{:keys [command timeout-ms]} cwd]
  (let [cmd (str command)
        safety (shell-lexer/catastrophic-command? cmd)]
    (if (:catastrophic? safety)
      {:ok? false
       :blocked? true
       :error (str "Blocked unsafe recipe command (" (name (or (:reason safety) :catastrophic)) ")")}
      (let [ms (long (or timeout-ms 30000))
            out-sw (java.io.StringWriter.)
            err-sw (java.io.StringWriter.)
            proc (apply p/process {:in ""
                                   :dir cwd
                                   :out out-sw
                                   :err err-sw
                                   :env (platform/ensure-bb-exe-on-path (tproc/sanitized-shell-env (System/getenv)))}
                        (platform/shell-argv cmd))
            res (deref proc ms ::timeout)]
        (if (= res ::timeout)
          (do (try (p/destroy-tree proc) (catch Exception e
                                           (binding [*out* *err*]
                                             (println (str "[recipes] destroy error: " (.getMessage e))))))
              (deref proc 200 nil)
              {:ok? false
               :timed-out? true
               :exit 124
               :out (str/trim (.toString out-sw))
               :err (str/trim (.toString err-sw))
               :error "step timeout"})
          {:ok? (zero? (long (:exit res)))
           :exit (long (:exit res))
           :out (str/trim (.toString out-sw))
           :err (str/trim (.toString err-sw))})))))

(defn- run-single-step [step params opts seen]
  (case (:kind step)
    :note {:status :passed :text (:text step)}
    :check (if (and (:fn step) ((:fn step) params))
             {:status :passed}
             {:status :failed :error "check predicate returned false"})
    :shell (let [res (run-shell-step step (or (:cwd opts) (System/getProperty "user.dir")))]
             (if (:ok? res)
               (cond-> {:status :passed :exit 0 :out (:out res)}
                 (not (str/blank? (:err res))) (assoc :err (:err res)))
               (cond-> {:status :failed
                        :exit (:exit res)
                        :error (or (:error res) "shell failed")}
                 (:blocked? res) (assoc :blocked? true)
                 (:timed-out? res) (assoc :timed-out? true)
                 (not (str/blank? (:out res))) (assoc :out (:out res))
                 (not (str/blank? (:err res))) (assoc :err (:err res)))))
    :recipe (let [target-id (str (:recipe step))
                  child (or (get-in opts [:registry target-id])
                            (first (filter #(= target-id (:id %)) (discover-recipes))))]
              (cond
                (nil? child) {:status :failed :error (str "unknown child recipe " target-id)}
                (contains? seen target-id) {:status :failed :error-kw :recipe-cycle
                                            :error (str "cycle detected: " target-id)}
                :else {:status :cycle-check-pass :child child}))
    {:status :failed :error (str "unknown step kind: " (:kind step))}))

(declare execute-recipe)

(defn- execute-with-retries [step params opts seen]
  (let [max-tries (inc (long (or (:retry step) 0)))]
    (loop [attempt 1]
      (let [r (run-single-step step params opts seen)]
        (cond
          (= :cycle-check-pass (:status r))
          (execute-recipe (:child r) (or (:with step) {}) opts seen)

          (or (= :passed (:status r)) (true? (:ok? r)) (>= attempt max-tries))
          (assoc r :attempts attempt)

          :else (recur (inc attempt)))))))

(defn- execute-recipe [recipe provided opts seen]
  (let [rid (str (:id recipe))]
    (if (contains? seen rid)
      {:ok? false :id rid :error :recipe-cycle :receipts []}
      (let [plan (plan-recipe recipe provided)]
        (if-not (:ok? plan)
          {:ok? false :id rid :errors (:errors plan) :receipts []}
          (let [next-seen (conj seen rid)]
            (loop [rem (:steps plan) receipts []]
              (if (empty? rem)
                {:ok? true :id rid :receipts receipts}
                (let [step (first rem)]
                  (if-not (condition-passes? (:when step))
                    (recur (rest rem) (conj receipts {:id (:id step) :status :skipped}))
                    (let [r (execute-with-retries step (:params plan) opts next-seen)
                          rec (assoc r :id (:id step))]
                      (cond
                        (or (:error-kw r) (keyword? (:error r)))
                        {:ok? false :id rid :error (or (:error-kw r) (:error r))
                         :receipts (conj receipts rec)}
                        (and (or (= :failed (:status r)) (false? (:ok? r)))
                             (not= :continue (:on-error step)))
                        {:ok? false :id rid :error :step-failed :receipts (conj receipts rec)}
                        :else (recur (rest rem) (conj receipts rec))))))))))))))

(defn run-recipe!
  "Execute typed `recipe` with `provided` params and optional durable checkpoint saving."
  ([recipe provided] (run-recipe! recipe provided {}))
  ([recipe provided {:keys [save?] :or {save? false} :as opts}]
   (let [run-id (str (or (:id recipe) "recipe") "-" (subs (str (random-uuid)) 0 8))
         res (assoc (execute-recipe recipe provided opts #{}) :run-id run-id)]
     (if-not save?
       res
       (let [dir (fs/path (config/home) "state" "recipe-runs")
             path (str (fs/path dir (str run-id ".edn")))]
         (fs/create-dirs dir)
         (aio/write-private-file! path (pr-str res))
         (assoc res :run-path path))))))

(defn format-recipes-report
  ([] (format-recipes-report (System/getProperty "user.dir") (str (config/home))))
  ([ws home]
   (let [all (discover-recipes ws home)]
     (str "🍳 **Typed Automation Recipes** (" (count all) " available)\n"
          (str/join "\n"
                    (map (fn [{:keys [id title mode steps]}]
                           (str "• `" id "` — **" (or title id) "** ["
                                (count steps) " steps · mode=" (name (or mode :code)) "]"))
                         all))))))

(defn -main [& _]
  (println (format-recipes-report)))
