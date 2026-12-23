(ns bb-agent.code-graph
  "Static navigation and advisory samples. Reuse versioned per-file facts across restarts."
  (:require [bb-agent.graph-store :as store]
            [babashka.fs :as fs]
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

(def analysis-config "{:output {:format :edn :analysis true}}")

(defn- analyze [files]
  (fs/with-temp-dir [cfg {}]
    (let [cmd (into ["clj-kondo" "--config-dir" (str cfg) "--cache" "false"
                     "--config" analysis-config "--lint"] files)
          {:keys [exit out]} (apply proc/shell {:out :string :err :string :continue true :dir (str cfg)} cmd)
          data (when (#{0 2 3} exit) (edn/read-string out))]
      (when-not (:analysis data) (throw (ex-info "clj-kondo analysis unavailable" {})))
      (when (some #(= :syntax (:type %)) (:findings data))
        (throw (ex-info "Incomplete graph: source syntax errors" {})))
      (:analysis data))))

(defn- facts [{:keys [var-definitions var-usages namespace-usages]}]
  (let [defs (for [{:keys [ns name filename row end-row]} var-definitions]
               [filename [:def (str ns "/" name) row end-row]])
        refs (for [{:keys [from from-var to name filename arity]} var-usages
                   :when (and from-var to)]
               [filename [:ref (str from "/" from-var) (str to "/" name) (some? arity)]])]
    (reduce (fn [m [f x]] (update m f (fnil conj []) x)) {} (concat defs refs (for [{:keys [filename to]} namespace-usages] [filename [:uses (str to)]])))))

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
            {:defs defs
             :tests (into {} (for [[f xs] parts
                                   :let [file (str (fs/relativize root f))]
                                   :when (str/starts-with? file "test/")]
                               [file (set (for [[k n] xs :when (= k :uses)] n))]))} (mapcat identity (vals parts)))))

(defn- index [root]
  (locking cache
    (let [stamp (sources root)
          mem @cache
          hot? (= (:root mem) (str root))
          disk (when-not hot? (store/load-index root analysis-config))
          {:keys [previous parts graph]} (if hot? mem disk)]
      (when (empty? stamp) (throw (ex-info "No Clojure sources under src/ or test/" {})))
      (if (and graph (= stamp previous)) graph
          (let [changed (remove #(= (stamp %) (get previous %)) (keys stamp))
                retained (select-keys parts (remove (set changed) (keys stamp)))
                next-parts (reduce merge retained (map (comp facts analyze) (partition-all 150 changed)))
                result (assemble root next-parts)]
            (when (not= stamp previous)
              (store/save! root analysis-config {:previous stamp :parts next-parts}))
            (reset! cache {:root (str root) :previous stamp :parts next-parts :graph result})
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

(defn- candidates [{:keys [defs tests in] :as g} seed]
  (let [ns-name (first (str/split seed #"/"))
        base (-> (:file (defs seed)) (str/replace #"^src/" "test/") (str/replace #"\.[^.]+$" ""))
        paired (str base "_test")
        parents (:parents (traverse (or in {}) seed))
        refs (group-by #(:file (defs %)) (nodes g "tests" seed nil))]
    (for [[file imports] tests
          :let [stem (str/replace file #"\.[^.]+$" "")
                id (first (refs file))
                distance (when id (count (take-while some? (rest (iterate parents id)))))
                why (cond-> []
                      (= stem paired) (conj :paired)
                      (imports ns-name) (conj :namespace)
                      (and (not= stem paired) (str/starts-with? stem (str base "_"))) (conj :subsystem)
                      id (conj (if (= 1 distance) :direct :indirect) distance))]
          :when (seq why)]
      {:file file :id id :why why
       :score (+ (if (= stem paired) 90 0) (if (imports ns-name) 15 0)
                 (if (some #{:subsystem} why) 12 0) (if distance (/ 70.0 distance) 0))})))

(defn- rank-tests [g focus]
  (->> focus (mapcat #(candidates g %)) (sort-by (juxt (comp - :score) :file))
       (reduce (fn [m x] (if (contains? m (:file x)) m (assoc m (:file x) x))) {})
       vals (sort-by (juxt (comp - :score) :file))))

(defn- render [root defs id context?]
  (let [{:keys [file row end]} (defs id)]
    (str id " " file ":" row "\n"
         (when context?
           (with-open [r (io/reader (str (fs/path root file)))]
             (str (str/join "\n" (take (inc (- (or end row) row)) (drop (dec row) (line-seq r)))) "\n"))))))

(defonce ^:private busy (atom false))

(defn- hints [root ranges]
  (let [g (index root) small #(vec (take 3 (distinct %)))
        focus (small (sort (for [[id {:keys [file row end]}] (:defs g)
                                 [lo hi] (ranges file)
                                 :when (and (<= row hi) (<= lo (or end row)))] id)))
        picks (take 3 (rank-tests g focus))
        affected (map #(get-in g [:defs % :file]) (mapcat #(nodes g "impact" % nil) focus))]
    {:vars focus :callers (small (mapcat (:callers g {}) focus))
     :callees (small (mapcat (:callees g {}) focus))
     :affected (small affected) :tests (mapv :file picks)
     :test-evidence (mapv :why picks)
     :coverage "Static sample only. Dynamic or deleted references may be missing; keep all gates."}))

(defn- hunks [text]
  (second (reduce (fn [[f m] line]
                    (cond
                      (str/starts-with? line "diff --git ") [nil m]
                      (str/starts-with? line "+++ b/") [(subs line 6) m]
                      :else (if-let [[_ a n] (and f (re-find #"^@@ -[0-9,]+ \+([0-9]+)(?:,([0-9]+))? @@" line))]
                              (let [lo (parse-long a) hi (+ lo (dec (parse-long (or n "1"))))]
                                [f (update m f conj [lo (max hi lo)])])
                              [f m]))) [nil {}] (str/split-lines text))))

(defn- scope [tool {:keys [path cwd stdout start-line end-line]}]
  (case tool
    "git_diff" [(fs/real-path cwd) (hunks stdout)]
    "read_file" (when (and path (re-find #"\.(?:cljc?|cljs|bb)$" path))
                  (let [p (fs/real-path path)]
                    (when-let [root (first (filter #(fs/exists? (fs/path % ".git"))
                                                  (take-while some? (iterate fs/parent (fs/parent p)))))]
                      [root {(str (fs/relativize root p)) [[(or start-line 1) (or end-line Long/MAX_VALUE)]]}])))
    nil))

(defn advise [tool result wait-ms]
  (try
    (or (when (and (= :ok (:status result)) (#{"read_file" "git_diff"} tool))
          (let [[root ranges] (scope tool (or (first (filter :content (:files result))) result))]
            (when (and (some #(re-matches #"(?:src|test)/.+\.(?:cljc?|cljs|bb)" %) (keys ranges))
                       (fs/regular-file? (fs/path root "src/bb_agent/code_graph.clj")))
              (assoc result :code-graph
                     (if (compare-and-set! busy false true)
                       (deref (future (try (hints root ranges)
                                           (catch Exception _ :unavailable)
                                           (finally (reset! busy false)))) wait-ms :indexing)
                       :busy))))) result)
    (catch Exception _ result)))

(defn release-advice []
  (try
    (let [diff (fn [base] (:out (proc/shell {:out :string :err :string} "git" "diff" "--no-ext-diff" "--no-textconv" "-U0" base "--" "src" "test")))
          pending (diff "HEAD") clean? (str/blank? pending)]
      {:base (if clean? "HEAD^" "HEAD")
       :sample (:code-graph (advise "git_diff" {:status :ok :cwd "." :stdout (if clean? (diff "HEAD^") pending)} 30000) :unavailable)})
    (catch Exception _ :unavailable)))

(defn query [path {:keys [graph_op query target budget_chars]}]
  (try
    (let [root (fs/real-path path) g (index root) defs (:defs g)
          limit (max 0 (min 40000 (or budget_chars 6000)))]
      (when-not (defs query) (throw (ex-info "Use a known qualified namespace/var" {})))
      (loop [ids (seq (if (= graph_op "tests") (rank-tests g [query]) (nodes g graph_op query target))) text ""]
        (if (and ids (< (count text) limit))
          (let [s (str text (if (map? (first ids))
                              (let [{:keys [id file why]} (first ids)]
                                (str (or id "candidate") " " file ":" (get-in defs [id :row] 1) " " why "\n"))
                              (render root defs (first ids) (= graph_op "context"))))]
            (if (> (count s) limit)
              (recur ids (subs s 0 limit))
              (recur (next ids) s)))
          {:status :ok :executed? true :output text :truncated? (boolean ids)
           :coverage "Static internal var references only; dynamic dispatch, macros and unresolved uses may be missing."})))
    (catch Exception e {:status :error :executed? false :error (ex-message e)})))
