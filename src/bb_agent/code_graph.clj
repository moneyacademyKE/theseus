(ns bb-agent.code-graph
  "Static navigation and advisory samples. Reuse versioned per-file facts across restarts."
  (:require [bb-agent.graph-history :as history]
            [bb-agent.graph-facts :as facts]
            [bb-agent.graph-store :as store]
            [bb-agent.kondo :as kondo]
            [babashka.fs :as fs]
            [babashka.process :as proc]
            [clojure.edn :as edn]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(defonce ^:private cache (atom nil))

(defn- sources [root]
  (let [modules (fs/path root "modules")
        bases (cond-> [root]
                (and (fs/directory? modules) (not (fs/sym-link? modules)))
                (into (remove fs/sym-link? (fs/list-dir modules))))
        digest (java.security.MessageDigest/getInstance "SHA-256")]
    (into (sorted-map)
          (for [parent bases dir ["src" "test"]
                :let [base (fs/path parent dir)]
                :when (and (fs/directory? base) (not (fs/sym-link? base)))
                f (fs/glob base "**.{clj,cljc,cljs,bb}")
                :when (and (fs/regular-file? f) (= f (fs/real-path f)))]
            [(str f) (.encodeToString (java.util.Base64/getEncoder) (.digest digest (fs/read-all-bytes f)))]))))

(def analysis-config "{:output {:format :edn :analysis true}}")

(defn- analyze [files]
  (fs/with-temp-dir [cfg {}]
    (let [cmd (into [(kondo/bin!) "--config-dir" (str cfg) "--cache" "false"
                     "--config" analysis-config "--lint"] files)
          {:keys [exit out]} (apply proc/shell {:out :string :err :string :continue true :dir (str cfg)} cmd)
          data (when (#{0 2 3} exit) (edn/read-string out))]
      (when-not (:analysis data) (throw (ex-info "clj-kondo analysis unavailable" {})))
      (when (some #(= :syntax (:type %)) (:findings data))
        (throw (ex-info "Incomplete graph: source syntax errors" {})))
      (:analysis data))))

(defonce ^:private flights (atom {}))

(defn- remember [entries k snapshot]
  (let [entries (assoc (if (every? vector? (keys entries)) entries {}) k (assoc snapshot :at (System/nanoTime)))]
    (if (> (count entries) 4)
      (dissoc entries (key (apply min-key (comp :at val) entries)))
      entries)))

(defn- build [root k]
  (let [stamp (sources root)
        {:keys [previous parts graph]} (or (get @cache k) (store/load-index root analysis-config))]
    (when (empty? stamp) (throw (ex-info "No Clojure sources under src/, test/ or modules/" {})))
    (if (and graph (= stamp previous)) graph
        (let [changed (filterv #(not= (stamp %) (get previous %)) (keys stamp))
              retained (select-keys parts (remove (set changed) (keys stamp)))
              next-parts (reduce merge retained (map (comp facts/facts analyze) (partition-all 150 changed)))
              result (facts/assemble root next-parts)
              snapshot {:previous stamp :parts next-parts}]
          (when (not= stamp previous)
            (when-not (= stamp (sources root))
              (throw (ex-info "Sources changed during indexing; retry" {})))
            (store/save! root analysis-config snapshot))
          (swap! cache remember k (assoc snapshot :graph result))
          result))))

(defn index "Immutable static graph for a worktree; concurrent readers share one build." [path]
  (let [root (fs/real-path path) k [(str root) analysis-config]
        mine (delay (build root k))
        flight (get (swap! flights #(if (contains? % k) % (assoc % k mine))) k)]
    (try @flight
         (finally (when (identical? flight mine) (swap! flights dissoc k))))))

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
    "tests" (filter #(re-find #"(?:^|/)test/|_test\." (str (:file (defs %))))
                    (:order (traverse (:in g {}) id)))
    "context" (distinct (concat [id] (get-in g [:in id]) (get-in g [:out id])))
    "path" (let [parents (:parents (traverse (:out g {}) id))]
             (when-not (defs target) (throw (ex-info "Expected a known qualified target" {})))
             (when (contains? parents target) (reverse (take-while some? (iterate parents target)))))
    (throw (ex-info "Unknown graph operation" {}))))

(defn- candidates [{:keys [defs tests in] :as g} seed]
  (let [ns-name (first (str/split seed #"/"))
        base (-> (:file (defs seed)) (str/replace #"^((?:modules/[^/]+/)?)src/" "$1test/") (str/replace #"\.[^.]+$" ""))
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

(defn structural-rank [g focus]
  (->> focus (mapcat #(candidates g %)) (sort-by (juxt (comp - :score) :file))
       (reduce (fn [m x] (if (contains? m (:file x)) m (assoc m (:file x) x))) {})
       vals (sort-by (juxt (comp - :score) :file))))

(defn rank-tests [g focus]
  (let [ids (distinct (filter (:defs g {}) focus))
        sources (set (map #(get-in g [:defs % :file]) ids))
        links (group-by (comp second key)
                        (filter (fn [[[src file] _]] (and (sources src) (contains? (:tests g) file))) (:cochanges g)))
        static (group-by :file (mapcat #(candidates g %) ids))]
    (sort-by (juxt (comp - :score) :file)
      (for [file (distinct (concat (keys static) (keys links)))
            :let [xs (static file) best (first (sort-by (comp - :score) xs))
                  n (reduce + 0 (map val (links file)))
                  direct (count (filter #(some #{:direct} (:why %)) xs))]]
        {:file file :id (:id best)
         :why (cond-> (vec (:why best)) (pos? n) (conj :cochange n))
         :score (+ (:score best 0) (min 36 (* 9 direct))
                   (if (pos? n) (+ 16 (min 56 (* 14 n))) 0))}))))

(defn test-budget [defs ids]
  (let [size (count (distinct (keep #(get-in defs [% :file]) ids)))]
    (min 10 (+ 3 (* 2 (max 0 (dec size)))))))

(defn recommendations [g ids]
  (take (test-budget (:defs g) ids) (rank-tests g ids)))

(defn- render [root defs id context?]
  (let [{:keys [file row end]} (defs id)]
    (str id " " file ":" row "\n"
         (when context?
           (with-open [r (io/reader (str (fs/path root file)))]
             (str (str/join "\n" (take (inc (- (or end row) row)) (drop (dec row) (line-seq r)))) "\n"))))))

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
            (when (and (some #(re-matches #"(?:modules/[^/]+/)?(?:src|test)/.+\.(?:cljc?|cljs|bb)" %) (keys ranges))
                       (fs/regular-file? (fs/path root "src/bb_agent/code_graph.clj")))
              (assoc result :code-graph
                     (deref (future (try (hints root ranges)
                                         (catch Exception _ :unavailable))) wait-ms :indexing))))) result)
    (catch Exception _ result)))

(defn release-advice []
  (try
    (let [diff (fn [base] (:out (proc/shell {:out :string :err :string} "git" "diff" "--no-ext-diff" "--no-textconv" "-U0" base "--" "src" "test" "modules")))
          pending (diff "HEAD") clean? (str/blank? pending)]
      {:base (if clean? "HEAD^" "HEAD")
       :sample (:code-graph (advise "git_diff" {:status :ok :cwd "." :stdout (if clean? (diff "HEAD^") pending)} 30000) :unavailable)})
    (catch Exception _ :unavailable)))

(defn query [path {:keys [graph_op query target budget_chars]}]
  (try
    (let [root (fs/real-path path) g (index root) defs (:defs g)
          limit (max 0 (min 40000 (or budget_chars 6000)))]
      (when-not (defs query) (throw (ex-info "Use a known qualified namespace/var" {})))
      (loop [ids (seq (if (= graph_op "tests") (rank-tests (assoc g :cochanges (history/available root "HEAD")) [query]) (nodes g graph_op query target))) text ""]
        (if (and ids (< (count text) limit))
          (let [s (str text (if (map? (first ids))
                              (let [{:keys [id file why]} (first ids)]
                                (str (or id "candidate") " " file ":" (get-in defs [id :row] 1) " " why "\n"))
                              (render root defs (first ids) (= graph_op "context"))))]
            (if (> (count s) limit)
              (recur ids (subs s 0 limit))
              (recur (next ids) s)))
          {:status :ok :executed? true :output text :definition (defs query) :truncated? (boolean ids)
           :coverage "Static internal var references only; dynamic dispatch, macros and unresolved uses may be missing."})))
    (catch Exception e {:status :error :executed? false :error (ex-message e)})))
