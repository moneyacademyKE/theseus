(ns bb-agent.graph-facts
  (:require [babashka.fs :as fs]
            [edamame.core :as ed]))

(defn provenance [file]
  (let [[_ module dir] (re-find #"^(?:modules/([^/]+)/)?(src|test)/" file)]
    (cond-> {:source-root (if module (str "modules/" module "/" dir) dir)
             :kind (cond (= dir "test") :test module :module :else :core)}
      module (assoc :module (keyword module) :deployment :independent))))

(defn- registrations [filename]
  ;; Match literal registry entries by source position, never by spelling.
  (try
    (into {} (for [form (ed/parse-string-all (slurp filename)
                                             {:all true :auto-resolve (constantly 'unknown)
                                              :read-cond :allow :features #{:clj :bb}})
                   :when (and (seq? form) (#{'def 'defonce 'defn 'defn-} (first form)))
                   m (tree-seq coll? seq form) :when (map? m)
                   [k v] m :when (and (string? k) (symbol? v))]
               [((juxt :row :col) (meta v)) k]))
    (catch Exception _ {})))

(defn facts [{:keys [var-definitions var-usages namespace-usages]}]
  (let [registry (memoize registrations)
        defs (for [{:keys [ns name filename row end-row]} var-definitions]
               [filename [:def (str ns "/" name) row end-row]])
        uses (for [{:keys [filename from to row]} namespace-usages]
               [filename [:uses (str from) (str to) row]])
        refs (for [{:keys [from from-var to name filename arity row col name-row name-col]} var-usages
                   :when (and from-var to (not (#{'clojure.core 'cljs.core} to)))
                   :let [handler (when (and (nil? arity) (re-find #"handlers(?:-map)?$" (str from-var)))
                                   (get (registry filename) [name-row name-col]))
                         kind (cond handler :registered-handler
                                    (nil? arity) :references
                                    ;; Kondo emits synthetic arities for higher-order arguments.
                                    (nil? name-col) :callback
                                    :else :calls)]]
               [filename [:ref (str from "/" from-var) (str to "/" name) kind row col handler]])]
    (reduce (fn [m [f x]] (update m f (fnil conj []) x)) {} (concat defs uses refs))))

(defn- link [g k a b]
  (update-in g [k a] (fnil conj (sorted-set)) b))

(defn- connect [g file [tag a b kind row col handler]]
  (let [defs (:defs g)]
    (cond
      (= tag :uses)
      (update g :edges conj {:kind :requires :from a :to b :file file :row kind})

      (and (= tag :ref) (= file (:file (defs a))) (defs b))
      (let [edge (cond-> {:kind kind :from a :to b :file file :row row :col col}
                   handler (assoc :key handler))]
        (cond-> (-> g (update :edges conj edge) (link :out a b) (link :in b a))
          (= kind :calls) (link :callees a b)
          (= kind :calls) (link :callers b a)
          (and (= :test (:kind (defs a))) (not= :test (:kind (defs b))))
          (update :edges conj (assoc edge :kind :tests))))
      :else g)))

(defn assemble [root parts]
  (let [files (for [[path xs] (sort-by key parts)
                    :let [file (str (fs/relativize root path))]]
                [file (provenance file) xs])
        ;; Core definitions take precedence over independently deployed copies.
        defs (into {} (for [[file origin xs] (sort-by #(nil? (:module (second %))) files)
                            [tag id row end] xs :when (= tag :def)]
                        [id (assoc origin :file file :row row :end end)]))
        tests (into {} (for [[file origin xs] files :when (= :test (:kind origin))]
                         [file (set (for [[k _ n] xs :when (= k :uses)] n))]))]
    (reduce (fn [g [file _ xs]] (reduce #(connect %1 file %2) g xs))
            {:defs defs :tests tests :edges []} files)))
