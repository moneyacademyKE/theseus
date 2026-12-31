(ns bb-agent.repo-map
  "Structural Repo Map & Context Intelligence (v1.11.0).

   Zero-dependency multi-language symbol extraction, require/import dependency
   graph + PageRank-lite hub scoring, token-budgeted compact tree rendering,
   test-to-source pairing, mtime index cache, and stale/duplicate context pruning."
  (:require [bb-agent.blood-file-list :as blood-file-list]
            [bb-agent.code-graph :as graph]
            [bb-agent.graph-advice :as advice]
            [bb-agent.graph-changes :as changes]
            [bb-agent.graph-wiring :as wiring]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.platform :as platform]
            [bb-agent.tool.path :as tpath]
            [clojure.string :as str]))

(def ^:private ignored-dirs
  #{".git" "node_modules" "target" "build" ".cpcache" ".clj-kondo" "dist" ".shadow-cljs"})

(def ^:private supported-exts
  #{"clj" "cljc" "cljs" "bb" "js" "mjs" "ts" "tsx" "rs" "go" "py" "sh" "md"})

(def ^:private max-file-bytes (* 512 1024))
(defonce ^:private index-cache (atom {}))

(defn- ext-of [path]
  (some-> (fs/extension path) str/lower-case))

;; ── Multi-language Symbol & Edge Extractors ──────────────────────────────────

(defn extract-symbols
  "Extract structural symbol descriptors [{:kind :name :line :public?}] from source."
  [path content]
  (let [ext (ext-of path)
        lines (str/split-lines (str (or content "")))]
    (->> lines
         (map-indexed
          (fn [i line]
            (let [ln (inc i)]
              (cond
                (#{"clj" "cljc" "cljs" "bb"} ext)
                (condp re-find line
                  #"^\s*\((defn-|defn|defmacro|defprotocol|defrecord|defmulti)\s+([^\s\[\(]+)"
                  :>> (fn [[_ kind sym]]
                        {:kind (keyword kind) :name sym :line ln :public? (not= kind "defn-")})
                  nil)

                (#{"js" "mjs" "ts" "tsx"} ext)
                (condp re-find line
                  #"^\s*export\s+(?:async\s+)?function\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? true})
                  #"^\s*export\s+(?:const|let|var)\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :const :name sym :line ln :public? true})
                  #"^\s*(?:export\s+)?class\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ sym]] {:kind :class :name sym :line ln :public? true})
                  #"^\s*(?:export\s+)?(interface|type|enum)\s+([A-Za-z0-9_$]+)"
                  :>> (fn [[_ k sym]] {:kind (keyword k) :name sym :line ln :public? true})
                  nil)

                (= "rs" ext)
                (condp re-find line
                  #"^\s*(?:pub\s+)?(?:async\s+)?fn\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (str/includes? line "pub ")})
                  #"^\s*(?:pub\s+)?(struct|enum|trait)\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ k sym]] {:kind (keyword k) :name sym :line ln :public? (str/includes? line "pub ")})
                  nil)

                (= "go" ext)
                (condp re-find line
                  #"^\s*func\s+(?:\([^)]*\)\s+)?([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (Character/isUpperCase (.charAt ^String sym 0))})
                  #"^\s*type\s+([A-Za-z0-9_]+)\s+(struct|interface)"
                  :>> (fn [[_ sym k]] {:kind (keyword k) :name sym :line ln :public? true})
                  nil)

                (= "py" ext)
                (condp re-find line
                  #"^\s*class\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :class :name sym :line ln :public? (not (str/starts-with? sym "_"))})
                  #"^\s*(?:async\s+)?def\s+([A-Za-z0-9_]+)"
                  :>> (fn [[_ sym]] {:kind :fn :name sym :line ln :public? (not (str/starts-with? sym "_"))})
                  nil)

                (= "sh" ext)
                (when-let [[_ sym] (re-find #"^\s*(?:function\s+)?([A-Za-z0-9_-]+)\s*\(\)" line)]
                  {:kind :fn :name sym :line ln :public? true})

                (= "md" ext)
                (when-let [[_ hashes title] (re-find #"^(#{1,3})\s+(.+?)\s*$" line)]
                  {:kind (keyword (str "h" (count hashes))) :name title :line ln :public? true})

                :else nil))))
         (remove nil?)
         vec)))

(defn extract-ns
  "Extract Clojure namespace string if present."
  [content]
  (when-let [[_ ns-name] (re-find #"(?m)^\s*\(ns\s+([A-Za-z0-9_.-]+)" (str (or content "")))]
    ns-name))

(defn extract-deps
  "Extract required/imported module identifiers from source."
  [path content]
  (let [ext (ext-of path)
        s (str (or content ""))]
    (cond
      (#{"clj" "cljc" "cljs" "bb"} ext)
      (when-let [[_ req-block] (re-find #"(?s)\(:require(.*?)\)\s*(?:\(:|\))" s)]
        (->> (re-seq #"\[([A-Za-z0-9_.-]+)" req-block)
             (map second)
             distinct
             vec))

      (#{"js" "mjs" "ts" "tsx"} ext)
      (->> (re-seq #"from\s+['\"](?:\./|\.\./)([^'\"]+)['\"]" s)
           (map second)
           (map #(last (str/split % #"/")))
           distinct
           vec)

      :else [])))

;; ── Repository Indexing & PageRank-lite Scoring ──────────────────────────────

(defn- collect-repo-files-babashka [root]
  (let [root-file (fs/file root)
        out (transient [])]
    (letfn [(walk [^java.io.File dir rel-prefix]
              (when-let [children (.listFiles dir)]
                (doseq [^java.io.File child children]
                  (let [fname (.getName child)]
                    (cond
                      (.isDirectory child)
                      (when (and (not (contains? ignored-dirs fname))
                                 (not (fs/sym-link? child)))
                        (walk child (if rel-prefix (str rel-prefix "/" fname) fname)))

                      (.isFile child)
                      (when (and (contains? supported-exts (ext-of fname))
                                 (<= (.length child) max-file-bytes))
                        (conj! out {:rel (if rel-prefix (str rel-prefix "/" fname) fname)
                                    :abs (.getPath child)
                                    :mtime (.lastModified child)})))))))]
      (when (.isDirectory root-file)
        (walk root-file nil)))
    (->> (persistent! out)
         (sort-by :rel)
         vec)))

(defn- collect-repo-files-blood [root]
  (let [res (blood-file-list/list-files!
             (str root)
             {:ignore-dirs ignored-dirs
              :exts supported-exts
              :no-follow-dir-symlinks? true})]
    (when (:ok? res)
      (let [root-str (platform/posix-slashes (str root))
            prefix (if (str/ends-with? root-str "/") root-str (str root-str "/"))
            prefix-len (count prefix)
            out (transient [])]
        (doseq [abs-path (:files res)]
          (let [^java.io.File f (java.io.File. ^String abs-path)
                fname (.getName f)]
            (when (and (.isFile f)
                       (contains? supported-exts (ext-of fname))
                       (<= (.length f) max-file-bytes))
              (let [p-str (platform/posix-slashes (.getPath f))
                    rel (if (str/starts-with? p-str prefix)
                          (subs p-str prefix-len)
                          p-str)]
                (conj! out {:rel rel
                            :abs (.getPath f)
                            :mtime (.lastModified f)})))))
        (->> (persistent! out)
             (sort-by :rel)
             vec)))))

(defn- collect-repo-files [root]
  (or (when (and (blood-file-list/available?) (.isDirectory (fs/file root)))
        (collect-repo-files-blood root))
      (collect-repo-files-babashka root)))

(defn- recent-git-files [root]
  (try
    (let [{:keys [exit out]} (p/sh {:dir (str root) :continue true}
                                   "git" "log" "-n" "20" "--name-only" "--pretty=format:")]
      (if (zero? exit)
        (->> (str/split-lines out) (remove str/blank?) set)
        #{}))
    (catch Exception _ #{})))

(defn- compute-pagerank
  "O(V + E) PageRank-lite over reverse adjacency `rev-edges` and `out-edges`."
  [nodes out-edges rev-edges]
  (let [n (max 1 (count nodes))
        d 0.85
        base (/ (- 1.0 d) n)
        out-deg (into {} (map (fn [[src dsts]] [src (double (max 1 (count dsts)))]) out-edges))
        init (into {} (map (fn [k] [k (/ 1.0 n)]) nodes))]
    (reduce
     (fn [ranks _]
       (into {}
             (map (fn [u]
                    (let [in-srcs (get rev-edges u)
                          in-contrib (if (seq in-srcs)
                                       (reduce (fn [acc src]
                                                 (+ acc (/ (get ranks src 0.0)
                                                           (get out-deg src 1.0))))
                                               0.0
                                               in-srcs)
                                       0.0)]
                      [u (+ base (* d in-contrib))])))
             nodes))
     init
     (range 6))))

(defn build-index
  "Scan `root` and build {:files :edges :reverse-edges :pagerank :stats}."
  ([root] (build-index root {}))
  ([root {:keys [use-cache?] :or {use-cache? true}}]
   (let [root-str (str (fs/canonicalize root))
         entries (collect-repo-files root-str)
         sig (hash (mapv (juxt :rel :mtime) entries))
         cached (when use-cache? (get @index-cache root-str))]
     (if (and cached (= sig (:sig cached)))
       (:index cached)
       (let [recent (recent-git-files root-str)
             parsed (mapv (fn [{:keys [rel abs]}]
                            (let [content (try (slurp abs) (catch Exception _ ""))]
                              {:path rel
                               :ns (extract-ns content)
                               :symbols (extract-symbols rel content)
                               :deps (extract-deps rel content)
                               :recent? (contains? recent rel)}))
                          entries)
             ns->path (into {} (keep (fn [{:keys [ns path]}] (when ns [ns path])) parsed))
             base->path (into {} (map (fn [{:keys [path]}] [(str (fs/file-name path)) path]) parsed))
             out-edges (into {}
                             (map (fn [{:keys [path deps]}]
                                    [path (->> deps
                                               (keep #(or (get ns->path %) (get base->path %)))
                                               (remove #{path})
                                               set)]))
                             parsed)
             rev-edges (reduce (fn [m [src dsts]]
                                 (reduce (fn [acc dst] (update acc dst (fnil conj #{}) src)) m dsts))
                               {} out-edges)
             ranks (compute-pagerank (mapv :path parsed) out-edges rev-edges)
             files (mapv (fn [f]
                           (let [in-deg (count (get rev-edges (:path f)))]
                             (assoc f :in-degree in-deg :rank (get ranks (:path f) 0.0))))
                         parsed)
             idx {:root root-str
                  :files files
                  :edges out-edges
                  :reverse-edges rev-edges
                  :stats {:files (count files)
                          :symbols (reduce + 0 (map #(count (:symbols %)) files))
                          :edges (reduce + 0 (map count (vals out-edges)))}}]
         (when use-cache?
           (swap! index-cache assoc root-str {:sig sig :index idx}))
         idx)))))

(defn rank-files
  "Rank indexed files by PageRank authority, in-degree, recent git activity, and query match."
  ([index] (rank-files index {}))
  ([index {:keys [query]}]
   (let [terms (->> (str/split (str/lower-case (str (or query ""))) #"[^a-z0-9_.-]+")
                    (remove str/blank?)
                    vec)]
     (->> (:files index)
          (sort-by
           (fn [{:keys [path symbols rank recent? in-degree]}]
             (let [sym-text (str/lower-case (str/join " " (map :name symbols)))
                   path-l (str/lower-case path)
                   q-hits (reduce + 0
                                  (map (fn [t]
                                         (+ (if (str/includes? path-l t) 3 0)
                                            (if (str/includes? sym-text t) 2 0)))
                                       terms))]
               (- (+ (* 10.0 rank)
                     (* 1.5 in-degree)
                     (if recent? 1.0 0.0)
                     (* 2.5 q-hits))))))
          vec))))

(defn find-related-tests
  "Return test file paths likely associated with `source-path`."
  [index source-path]
  (let [f (first (filter #(= source-path (:path %)) (:files index)))
        target-ns (:ns f)
        stem (-> (fs/file-name source-path) (str/replace #"\.[A-Za-z0-9]+$" ""))]
    (->> (:files index)
         (filter (fn [{:keys [path deps]}]
                   (and (or (str/starts-with? path "test/") (str/includes? path "_test"))
                        (or (and target-ns (contains? (set deps) target-ns))
                            (str/includes? path stem)))))
         (mapv :path))))

;; ── Token-Budgeted Tree Renderer & Context Pruning ───────────────────────────

(defn render-repo-map
  "Render a compact structural Repo Map within `:budget-chars` (default 6000)."
  ([index] (render-repo-map index {}))
  ([index {:keys [budget-chars query] :or {budget-chars 6000}}]
   (let [ranked (rank-files index {:query query})
         cap (max 120 (long budget-chars))
         header (str "# Repo Map (files=" (get-in index [:stats :files])
                     ", symbols=" (get-in index [:stats :symbols])
                     ", edges=" (get-in index [:stats :edges]) ")\n")
         lines (map (fn [{:keys [path symbols in-degree]}]
                      (let [top-syms (->> symbols (filter :public?) (take 8) (map :name))
                            syms-str (if (seq top-syms)
                                       (str " :: " (str/join ", " top-syms))
                                       "")]
                        (str "- " path
                             (when (pos? in-degree) (str " [refs:" in-degree "]"))
                             syms-str "\n")))
                    ranked)]
     (loop [acc header remaining lines]
       (if (empty? remaining)
         acc
         (let [next-line (first remaining)]
           (if (> (+ (count acc) (count next-line)) cap)
             acc
             (recur (str acc next-line) (rest remaining)))))))))

(defn dedupe-file-reads
  "Replace earlier duplicate read_file tool results for the same path with
   compact superseded markers while preserving the newest read verbatim."
  [messages]
  (let [read-indices (->> messages
                          (map-indexed
                           (fn [i m]
                             (when (and (= :tool (:role m))
                                        (= "read_file" (get-in m [:tool/call :name])))
                               [i (get-in m [:tool/call :args :path])])))
                          (remove nil?))
        latest-by-path (into {} (map (fn [[i p]] [p i]) read-indices))]
    (->> messages
         (map-indexed
          (fn [i m]
            (if (and (= :tool (:role m))
                     (= "read_file" (get-in m [:tool/call :name])))
              (let [p (get-in m [:tool/call :args :path])]
                (if (< i (get latest-by-path p i))
                  (assoc m :content (str "[superseded earlier read of " p "]"))
                  m))
              m)))
         vec)))

(defn prune-stale-tool-outputs
  "Shrink older :tool messages outside the newest `:keep-recent` messages to
   `:max-stale-chars` to prevent forgotten logs from starving active context."
  ([messages] (prune-stale-tool-outputs messages {}))
  ([messages {:keys [keep-recent max-stale-chars]
              :or {keep-recent 6 max-stale-chars 160}}]
   (let [cutoff (max 0 (- (count messages) keep-recent))]
     (->> messages
          (map-indexed
           (fn [i m]
             (if (and (< i cutoff)
                      (= :tool (:role m))
                      (> (count (str (:content m))) max-stale-chars))
               (assoc m :content
                      (str (subs (str (:content m)) 0 max-stale-chars)
                           "\n... [pruned stale tool output]"))
               m)))
          vec))))

(defn- render-file-outline
  [label {:keys [ns deps symbols related-tests]} budget-chars]
  (let [cap (max 120 (long (or budget-chars 6000)))
        header (str "# File Outline: " label
                    (when ns (str " (ns " ns ")"))
                    " [symbols=" (count symbols) "]\n"
                    (when (seq deps) (str "Deps: " (str/join ", " deps) "\n"))
                    (when (seq related-tests)
                      (str "Related tests: " (str/join ", " related-tests) "\n")))
        lines (map (fn [{:keys [line kind name]}]
                     (str "L" line " " (clojure.core/name kind) " " name "\n"))
                   symbols)]
    (loop [acc header remaining lines]
      (if (empty? remaining)
        acc
        (let [nxt (first remaining)]
          (if (> (+ (count acc) (count nxt)) cap)
            (str acc "... [truncated " (count remaining) " more symbols]\n")
            (recur (str acc nxt) (rest remaining))))))))

(defn- file-outline-response
  [{:keys [target-file root-dir rel-file include_tests budget_chars]}]
  (cond
    (tpath/protected-secret-path? target-file)
    {:status :error :executed? false :error (str "Refused: protected secret path: " target-file)}

    (not (fs/regular-file? target-file))
    {:status :error :executed? false :error (str "File not found: " target-file)}

    (> (fs/size target-file) max-file-bytes)
    {:status :error :executed? false :error (str "File too large for outline: " target-file)}

    (tpath/binary-file? target-file)
    {:status :error :executed? false :error (str "Refused: binary file: " target-file)}

    :else
    (let [content (slurp (str target-file))
          ns-name (extract-ns content)
          deps (extract-deps (str target-file) content)
          syms (extract-symbols (str target-file) content)
          rel-tests (when (and include_tests root-dir (fs/directory? root-dir))
                      (let [idx (build-index root-dir)
                            canon-root (platform/posix-slashes (fs/canonicalize root-dir))
                            canon-file (platform/posix-slashes (fs/canonicalize target-file))
                            rel (or rel-file
                                    (when (str/starts-with? canon-file (str canon-root "/"))
                                      (subs canon-file (inc (count canon-root)))))]
                        (when rel (find-related-tests idx rel))))
          label (or rel-file (str target-file))
          info {:ns ns-name :deps deps :symbols syms :related-tests rel-tests}]
      (cond-> {:status :ok
               :executed? true
               :mode :file-outline
               :path (str target-file)
               :ns ns-name
               :deps deps
               :symbols syms
               :output (render-file-outline label info budget_chars)}
        rel-tests (assoc :related-tests rel-tests)))))

(defn- planning-report [{:keys [defs in tests]} targets]
  (when-not (and (seq targets) (every? defs targets))
    (throw (ex-info "Use known qualified namespace/var targets" {})))
  ;; Adapt the cached reverse index to the snapshot pairs without reparsing sources.
  (changes/planning-capsule
   {:defs defs
    :edges (for [id targets caller (get in id)] [caller id])
    :tests (for [[file namespaces] tests n namespaces] [n file])}
   targets))

(defn- graph-response [root {:keys [graph_op query targets mode baseline candidate budget_chars] :as args}]
  (try
    (let [g (delay (graph/index root))
          report (case graph_op
                   ("architecture" "wiring" "siblings" "observations")
                   (wiring/report (fs/real-path root) (when-not (= graph_op "observations") @g) graph_op query)
                   "metrics" {:metrics (advice/metrics)}
                   "changes" (changes/analyze {:root root :mode (keyword (or mode "combined"))
                                               :baseline baseline :candidate candidate})
                   "planning" (planning-report @g (or targets [query]))
                   "relationships"
                   (do (when (str/blank? query) (throw (ex-info "Provide a namespace or qualified var" {})))
                       {:relationships (filterv #(or (= query (:from %)) (= query (:to %))) (:edges @g))})
                   nil)]
      (if report
        (let [text (pr-str report)
              end (max 0 (min (count text) 40000 (or budget_chars 6000)))]
          (assoc report :status :ok :executed? true :output (subs text 0 end) :truncated? (< end (count text))))
        (graph/query root args)))
    (catch Exception e {:status :error :executed? false :error (ex-message e)})))

(defn handlers-map
  "Tool handler map for `bb-agent.tool`."
  []
  {"repo_map" (fn [{:keys [path file query budget_chars include_tests graph_op] :as args}]
                (let [dir-or-file (or (not-empty (str path)) ".")
                      file-s (not-empty (str/trim (str (or file ""))))]
                  (cond
                    graph_op (graph-response dir-or-file args)
                    file-s
                    (let [f-path (if (fs/absolute? file-s)
                                   (fs/path file-s)
                                   (fs/path dir-or-file file-s))]
                      (file-outline-response {:target-file f-path
                                              :root-dir dir-or-file
                                              :rel-file file-s
                                              :include_tests (boolean include_tests)
                                              :budget_chars budget_chars}))

                    (fs/regular-file? dir-or-file)
                    (file-outline-response {:target-file (fs/path dir-or-file)
                                            :root-dir (some-> (fs/parent dir-or-file) str)
                                            :include_tests (boolean include_tests)
                                            :budget_chars budget_chars})

                    :else
                    (let [idx (build-index dir-or-file)]
                      {:status :ok
                       :executed? true
                       :output (render-repo-map idx {:query query
                                                     :budget-chars (or budget_chars 6000)})
                       :stats (:stats idx)}))))})

(defn -main [& args]
  (let [dir (or (first args) ".")
        idx (build-index dir {:use-cache? false})]
    (println (render-repo-map idx {:budget-chars 4000}))))
