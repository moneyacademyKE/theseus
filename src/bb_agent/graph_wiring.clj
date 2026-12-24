(ns bb-agent.graph-wiring
  "Static registry evidence and graph checks. Never load the inspected namespaces."
  (:require [bb-agent.graph-architecture :as arch]
            [babashka.fs :as fs]
            [bb-agent.graph-runtime :as runtime]
            [clojure.string :as str]
            [edamame.core :as ed]))

(defn- nodes [form]
  (tree-seq #(and (coll? %) (not (and (seq? %) (#{'quote 'comment} (first %))))) seq form))

(defn- fact [file form kind tool value]
  {:file file :row (:row (meta form)) :kind kind :tool tool :value value})

(defn- registry [file form]
  (let [id (str (second form))
        body (mapcat nodes (drop 2 form))
        maps (filter map? body)
        kind (cond
               (re-matches #"(?:tool-name-|tool-)?aliases" id) :alias
               (re-matches #"(?:tool-)?handlers(?:-map)?" id) :handler
               (re-matches #"(?:tool-)?routes" id) :route)]
    (concat
     (when (re-find #"definition|schema|^tools$" id)
       (for [m maps :let [n (or (:name m) (get m "name"))] :when (string? n)]
         (fact file m :schema n nil)))
     (when kind
       (for [m maps [k v] m :when (string? k)]
         (fact file m kind k (cond (symbol? v) (str v) (string? v) v (and (= kind :route) (seq? v)) (str (first v))))))
     (when (= id "handlers")
       (for [s body :when (and (symbol? s) (namespace s) (#{"handlers" "handlers-map" "tool-handlers"} (name s)))]
         (fact file form :module nil (str s))))
     (when (#{"execute-tool-request" "handle-tool-request" "dispatch"} id)
       (for [x body :when (and (seq? x) (= 'case (first x))
                             (some #{:tool/name 'tool-name 'tool} (nodes (second x))))
           [k v] (partition 2 (drop 2 x)) :when (string? k)]
       (fact file x :route k (str (if (seq? v) (first v) v)))))
     (when (#{"execute-tool-request" "handle-tool-request" "dispatch"} id)
       (for [x body :when (and (seq? x) (symbol? (first x)))
             :let [k (case (name (first x))
                       ("advise" "redact-deep") :post-processing
                       ("get" "get-in") (when (= 'handlers (second x)) :dispatch)
                       "handlers" :dispatch nil)] :when k]
         (fact file x k nil (if (= k :dispatch) "handlers" (str (first x))))))
     (when (= id "handle-tool-request")
       (when-let [call (some #(when (and (seq? %) (= 'run-discover-tools (first %))) %) body)]
         [(fact file call :route "discover_tools" "run-discover-tools")])))))

(defn- scan [root path]
  (let [file (str (fs/relativize root path))]
    (try
      (let [forms (ed/parse-string-all (slurp (str path))
                                       {:all true :read-eval false :auto-resolve (constantly 'local)
                                        :read-cond :allow :features #{:bb :clj}})
            ns-form (first (filter #(and (seq? %) (= 'ns (first %))) forms))
            ns-name (str (second ns-form))
            aliases (into {} (for [v (nodes ns-form) :when (vector? v)
                                   [k a] (partition 2 (rest v)) :when (= :as k)]
                               [(str a) (str (first v))]))]
        (cond
          (re-find #"(?:^|/)test/" file)
          (vec (for [f forms :when (and (seq? f) (re-find #"(?:^|/)deftest$" (str (first f))))
                     call (nodes f) :when (and (seq? call) (symbol? (first call))
                                                 (#{"handle-tool-request" "execute-tool-request"
                                                    "run" "dispatch"} (name (first call))))
                     arg (rest call)
                     :let [s (if (map? arg) (or (:tool/name arg) (:name arg)) arg)]
                     :when (string? s)]
                 (fact file call :test s (str (second f)))))
          (str/ends-with? file "module.edn")
          (vec (for [n (:namespaces (first forms))] (fact file (first forms) :manifest nil (str n))))
          :else
          (into [(fact file ns-form :namespace nil ns-name)]
                (for [f forms :when (and (seq? f) (#{'def 'defonce 'defn 'defn-} (first f)))
                      x (registry file f)
                      :let [[prefix local] (str/split (str (:value x)) #"/" 2)]]
                  (assoc x :owner (str ns-name "/" (second f))
                         :target (when (and (:value x) (not= :alias (:kind x)))
                                   (if local (str (get aliases prefix prefix) "/" local)
                                                     (str ns-name "/" prefix))))))))
      (catch Exception _ [(fact file nil :parse-error nil nil)]))))

(defn- inventory [root]
  (let [root (fs/absolutize root)]
    (group-by :kind
              (mapcat #(scan root %)
                      (sort (for [dir ["src" "test" "modules"]
                                  :let [base (fs/path root dir)] :when (fs/directory? base)
                                  p (fs/glob base "**")
                                  :when (and (fs/regular-file? p) (not (fs/sym-link? p))
                                             (re-find #"(?:\.cljc?$|/module\.edn)$" (str p)))] p))))))

(defn- resolve-alias [aliases tool]
  (loop [n tool seen #{}]
    (cond (seen n) nil
          (contains? aliases n) (recur (aliases n) (conj seen n))
          :else n)))

(defn- wiring [idx g tool]
  (let [aliases (into {} (map (juxt :tool :value) (:alias idx)))
        n (resolve-alias aliases tool)
        sites (fn [k] (filterv #(= n (:tool %)) (idx k)))
        schemas (sites :schema) handlers (sites :handler) routes (sites :route)
        modules (set (map :target (:module idx)))
        owners (set (map :owner handlers))
        registrations (filterv #(owners (:target %)) (:module idx))
        dispatch (filterv #(or (owners (:target %))
                               (some (fn [m] (= (:target %) (:owner m))) registrations))
                          (:dispatch idx))
        tests (filterv #(and n (= n (resolve-alias aliases (:tool %)))) (:test idx))
        callers (for [h (concat handlers routes) c (get-in g [:in (:target h)])
                      :when (re-find #"(?:^|/)test/" (str (get-in g [:defs c :file])))] c)
        defects (cond-> []
                  (nil? n) (conj :alias-cycle)
                  (and (aliases tool) (some #(= tool (:tool %)) (:schema idx))) (conj :alias-shadow)
                  (and n (aliases tool) (empty? schemas)) (conj :dangling-alias)
                  (empty? schemas) (conj :missing-schema)
                  (> (count schemas) 1) (conj :duplicate-schema)
                  (and (seq handlers) (seq routes)) (conj :shadowed-handler)
                  (and (empty? handlers) (empty? routes)) (conj :missing-handler)
                  (> (count handlers) 1) (conj :duplicate-handler)
                  (> (count routes) 1) (conj :duplicate-route)
                  (and (or (seq modules) (seq (:dispatch idx)))
                       (some #(not (or (modules (:owner %))
                                       (some #{(:owner %)} (map :target dispatch)))) handlers)) (conj :unwired-module)
                  (some #(and (seq (:defs g)) (:target %) (not (contains? (:defs g) (:target %)))) handlers)
                  (conj :unresolved-handler)
                  (some #(and (seq (:defs g)) (:target %) (not (contains? (:defs g) (:target %)))) routes)
                  (conj :unresolved-route)
                  (and (empty? tests) (empty? callers)) (conj :missing-test)
                  (and (empty? tests) (seq callers)) (conj :missing-public-route-test))]
    {:tool tool :canonical n :schemas schemas :handlers handlers :routes routes
     :registrations registrations :dispatch dispatch
     :post-processing (if (or (seq dispatch) (seq routes)) (vec (:post-processing idx)) [])
     :aliases (filterv #(or (= tool (:tool %)) (= n (:value %))) (:alias idx))
     :tests tests :test-callers (vec (sort (distinct callers))) :defects defects :ok? (empty? defects)}))

;; Iterative DFS finish order; the transpose pass groups mutually reachable vars.
(defn- visit [adj [seen order] root]
  (loop [stack [[root false]] seen seen order order]
    (if-let [[v exit?] (peek stack)]
      (cond exit? (recur (pop stack) seen (conj order v))
            (seen v) (recur (pop stack) seen order)
            :else (recur (into (conj (pop stack) [v true]) (map #(vector % false) (adj v)))
                         (conj seen v) order))
      [seen order])))

(defn- cycles [{:keys [defs out]}]
  (let [adj (into {} (for [v (keys defs)] [v (filterv #(contains? defs %) (get out v))]))
        rev (reduce-kv (fn [m a bs] (reduce #(update %1 %2 conj a) m bs)) {} adj)
        order (second (reduce (partial visit adj) [#{} []] (keys defs)))]
    (loop [todo (rseq order) seen #{} result []]
      (if-let [v (first todo)]
        (let [[seen component] (visit rev [seen []] v)]
          (recur (next todo) seen (cond-> result (> (count component) 1) (conj (vec (sort component))))))
        (vec (sort result))))))

(defn- architecture [idx g]
  (let [tools (sort (set (map :tool (mapcat idx [:schema :handler :route :alias]))))
        namespaces (set (map :value (:namespace idx)))
        groups (cycles g)
        defects (vec (concat
                      (for [t tools k (:defects (wiring idx g t))] {:kind k :tool t})
                      (for [m (:manifest idx) :when (not (namespaces (:value m)))]
                        {:kind :missing-module :namespace (:value m) :file (:file m)})
                      (for [m (:parse-error idx)] (select-keys m [:kind :file]))
                      (for [c groups] {:kind :cycle :vars c})))]
    (merge (arch/review g)
           {:tools (vec tools) :cycles groups :defects defects :ok? (empty? defects)})))

(defn regressions
  "Only new defects, not net count changes or shifted source rows."
  [before after]
  (into (into (filterv (complement (set (:defects before))) (:defects after))
              (map (fn [edge] {:kind :core-to-module-call :edge edge})
                   (remove (set (:core-to-module-calls before)) (:core-to-module-calls after))))
        (for [t (:tools before)
              :when (and (not-any? #(= t (:tool %)) (:defects before))
                         (not (contains? (set (:tools after)) t)))]
          {:kind :removed-capability :tool t})))

(defn report [root g op query]
  (let [q (str query) op (keyword op)]
    (assoc
     (case op
       :architecture (architecture (inventory root) g)
       :wiring (let [r (wiring (inventory root) g q)
                 n (:canonical r)]
                   (assoc r :observations (if n (runtime/observations n) [])
                            :evidence (if n (runtime/evidence n) [])))
       :observations (let [tool (when-not (str/blank? q) q)]
                       {:observations (runtime/observations tool) :evidence (runtime/evidence tool)})
       :siblings
       (let [file (get-in g [:defs q :file])
             peers (set (concat (mapcat #(get-in g [:out %]) (get-in g [:in q]))
                                (mapcat #(get-in g [:in %]) (get-in g [:out q]))))]
         {:var q :found? (boolean (get-in g [:defs q]))
          :siblings (vec (sort (for [[v d] (:defs g) :when (and (not= q v) (or (peers v) (and file (= file (:file d)))))] v)))})
       (throw (ex-info "Unknown graph wiring operation" {:op op})))
     :op op :query q)))
