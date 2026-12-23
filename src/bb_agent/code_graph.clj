(ns bb-agent.code-graph
  "Opt-in static navigation. Cache only the last repository in process."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defonce ^:private cache (atom nil))

(defn- sources [root]
  (into (sorted-map)
        (for [dir ["src" "test"]
              :let [base (fs/path root dir)]
              :when (and (fs/directory? base) (not (fs/sym-link? base)))
              f (fs/glob base "**.{clj,cljc,cljs,bb}")
              :when (and (fs/regular-file? f) (= f (fs/real-path f)))]
          [(str f) [(str (fs/last-modified-time f)) (fs/size f)]])))

(defn- analyze [files]
  (fs/with-temp-dir [cfg {}]
    (let [cmd (into ["clj-kondo" "--config-dir" (str cfg) "--cache" "false"
                     "--config" "{:output {:format :edn :analysis true}}" "--lint"] files)
          {:keys [exit out]} (apply proc/shell {:out :string :err :string :continue true :dir (str cfg)} cmd)
          data (when (#{0 2 3} exit) (edn/read-string out))]
      (when-not (:analysis data) (throw (ex-info "clj-kondo analysis unavailable" {})))
      (when (some #(= :syntax (:type %)) (:findings data))
        (throw (ex-info "Incomplete graph: source syntax errors" {})))
      (:analysis data))))

(defn- facts [{:keys [var-definitions var-usages]}]
  (let [defs (for [{:keys [ns name filename row end-row]} var-definitions]
               [filename [:def (str ns "/" name) row end-row]])
        refs (for [{:keys [from from-var to name filename arity]} var-usages
                   :when (and from-var to)]
               [filename [:ref (str from "/" from-var) (str to "/" name) (some? arity)]])]
    (reduce (fn [m [f x]] (update m f (fnil conj []) x)) {} (concat defs refs))))

(defn- connect [g a b call?]
  (let [add (fn [g k x y] (update-in g [k x] (fnil conj (sorted-set)) y))]
    (cond-> (-> g (add :out a b) (add :in b a))
      call? (add :callees a b)
      call? (add :callers b a))))

(defn- assemble [root parts]
  (let [defs (into {} (for [[file xs] (sort-by key parts)
                            [kind id row end] xs :when (= :def kind)]
                        [id {:file (str (fs/relativize root file)) :row row :end end}]))]
    (reduce (fn [g [kind a b call?]]
              (if (and (= :ref kind) (defs a) (defs b)) (connect g a b call?) g))
            {:defs defs} (mapcat identity (vals parts)))))

(defn- index [root]
  (locking cache
    (let [stamp (sources root)
          {:keys [previous parts graph]} @cache]
      (when (empty? stamp) (throw (ex-info "No Clojure sources under src/ or test/" {})))
      (if (= stamp previous) graph
          (let [changed (remove #(= (stamp %) (get previous %)) (keys stamp))
                retained (select-keys parts (remove (set changed) (keys stamp)))
                next-parts (reduce merge retained (map (comp facts analyze) (partition-all 150 changed)))
                result (assemble root next-parts)]
            (reset! cache {:previous stamp :parts next-parts :graph result})
            result)))))

(defn- traverse [edges start]
  (loop [queue [start] i 0 parents {start nil}]
    (if (= i (count queue)) {:order (rest queue) :parents parents}
        (let [x (queue i) fresh (remove #(contains? parents %) (edges x))]
          (recur (into queue fresh) (inc i) (reduce #(assoc %1 %2 x) parents fresh))))))

(defn- nodes [{:keys [defs] :as g} op id target]
  (case op
    "lookup" [id]
    "callers" (get-in g [:callers id])
    "callees" (get-in g [:callees id])
    "impact" (:order (traverse (:in g {}) id))
    "tests" (filter #(re-find #"^(test/)|_test\." (:file (defs %)))
                    (:order (traverse (:in g {}) id)))
    "context" (distinct (concat [id] (get-in g [:in id]) (get-in g [:out id])))
    "path" (let [parents (:parents (traverse (:out g {}) id))]
             (when-not (defs target) (throw (ex-info "Expected a known qualified target" {})))
             (when (contains? parents target) (reverse (take-while some? (iterate parents target)))))
    (throw (ex-info "Unknown graph operation" {}))))

(defn- render [root defs id context?]
  (let [{:keys [file row end]} (defs id)]
    (str id " " file ":" row "\n"
         (when context?
           (with-open [r (io/reader (str (fs/path root file)))]
             (str (str/join "\n" (take (inc (- (or end row) row)) (drop (dec row) (line-seq r)))) "\n"))))))

(defn query [path {:keys [graph_op query target budget_chars]}]
  (try
    (let [root (fs/real-path path) g (index root) defs (:defs g)
          limit (max 0 (min 40000 (or budget_chars 6000)))]
      (when-not (defs query) (throw (ex-info "Use a known qualified namespace/var" {})))
      (loop [ids (seq (nodes g graph_op query target)) text ""]
        (if (and ids (< (count text) limit))
          (let [s (str text (render root defs (first ids) (= graph_op "context")))]
            (if (> (count s) limit)
              (recur ids (subs s 0 limit))
              (recur (next ids) s)))
          {:status :ok :executed? true :output text :truncated? (boolean ids)
           :coverage "Static internal var references only; dynamic dispatch, macros and unresolved uses may be missing."})))
    (catch Exception e {:status :error :executed? false :error (ex-message e)})))
