(ns bb-agent.workflow-kit
  "Extended CodeGraph, outline, fast-test, and search-and-read helpers for
   Turbo Code Mode `run_workflow` scripts (v2.55.0, ADR 0257)."
  (:require [babashka.classpath :as cp]
            [babashka.fs :as fs]
            [bb-agent.code-graph :as code-graph]
            [bb-agent.graph-changes :as graph-changes]
            [clojure.string :as str]
            [clojure.test :as clj-test]))

(defn file-outline
  "Return top-level Clojure definitions [{:line N :kind k :name s}] for `path`
   in O(n) without reading the entire body into context."
  [path]
  (if-not (fs/regular-file? (str path))
    {:status :error :error/message (str "File not found: " path)}
    (let [lines (str/split-lines (slurp (str path)))
          defs (->> lines
                    (keep-indexed
                     (fn [i line]
                       (when-let [[_ kind nm]
                                  (re-find #"^\((defn-?|defmacro|defmethod|defmulti|defprotocol|defrecord|deftype|deftest|def)\s+(?:\^[^\s]+\s+)?([^\s\(\)\[\]\{\}]+)"
                                           line)]
                         {:line (inc i) :kind kind :name nm})))
                    vec)]
      {:status :ok :path (str path) :lines (count lines) :defs defs})))

(defn- path->test-ns [p]
  (-> (str p)
      (str/replace #"^.*/test/" "")
      (str/replace #"^test/" "")
      (str/replace #"\.clj$" "")
      (str/replace "/" ".")
      (str/replace "_" "-")))

(defn- ns-sym->rel-path [ns-sym]
  (str (-> (str ns-sym)
           (str/replace "." "/")
           (str/replace "-" "_"))
       ".clj"))

(defn- ensure-cwd-classpath!
  "Ensure `<cwd>/src` and `<cwd>/test` are on Babashka's classpath when present."
  [cwd]
  (let [root (str (or cwd "."))
        sep java.io.File/pathSeparator
        existing (set (some-> (cp/get-classpath)
                              (str/split (re-pattern (java.util.regex.Pattern/quote sep)))))]
    (doseq [sub ["src" "test"]]
      (let [dir (fs/path root sub)]
        (when (fs/directory? dir)
          (let [d (str (fs/canonicalize dir))]
            (when-not (or (contains? existing d) (contains? existing (str dir)))
              (cp/add-classpath d))))))))

(defn- resolve-test-file-candidate [cwd path ns-sym]
  (let [p (fs/path (str path))
        root (str (or cwd "."))
        candidates (if (fs/absolute? p)
                     [p (fs/path root "test" (ns-sym->rel-path ns-sym))]
                     [(fs/path root (str path))
                      (fs/path root "test" (ns-sym->rel-path ns-sym))
                      p])]
    (first (filter fs/regular-file? candidates))))

(defn- require-test-ns!
  "Reload `ns-sym`, falling back to `load-file` on the resolved test file path
   when `require` reports the namespace missing from classpath."
  [cwd path ns-sym]
  (try
    (require ns-sym :reload)
    (catch Exception e
      (let [missing? (or (instance? java.io.FileNotFoundException e)
                         (boolean (re-find #"(?i)Could not (?:find namespace|locate)"
                                           (str (ex-message e)))))
            candidate (resolve-test-file-candidate cwd path ns-sym)]
        (if (and missing? candidate)
          (load-file (str candidate))
          (throw e))))))

(defn- run-in-host-ctx!
  "Execute `f` on a fresh daemon Thread so Babashka's thread-local SCI context
   is not pinned to the sandboxed `run_workflow` ctx (where `require` and
   `load-file` cannot locate `clojure.test` or repo namespaces)."
  [f]
  (let [p (promise)
        th (doto (Thread. (fn []
                            (try
                              (deliver p {:ok true :val (f)})
                              (catch Throwable t
                                (deliver p {:ok false :err t})))))
             (.setDaemon true))]
    (.start th)
    (try
      (let [res (deref p)]
        (if (:ok res)
          (:val res)
          (throw (:err res))))
      (catch InterruptedException e
        (.interrupt th)
        (throw e)))))

(defn- clip-index
  "Coerce a clip bound to an integer, falling back to `fallback` when the value
   is not a usable number."
  [x fallback]
  (cond
    (number? x) (long x)
    (string? x) (or (parse-long (str/trim x)) fallback)
    :else fallback))

(defn clip
  "Clamp a substring window to the string length instead of throwing
   `Range [start, end) out of bounds for length N`.

   Every fixed-offset `(subs s 0 N)` in a workflow script is a crash waiting for
   empty tool output: an empty result has length 0, so the slice throws and the
   whole round is lost. `(clip s n)` and `(clip s start end)` return the clamped
   window instead, and treat a nil/blank input as the empty string."
  ([s n]
   (let [t (str (or s ""))
         len (count t)]
     (subs t 0 (max 0 (min len (clip-index n len))))))
  ([s start end]
   (let [t (str (or s ""))
         len (count t)
         lo (max 0 (min len (clip-index start 0)))
         hi (max lo (min len (clip-index end len)))]
     (subs t lo hi))))

(defn build-kit-bindings
  "Build extended CodeGraph/outline/test/search-and-read SCI bindings."
  [{:keys [cfg call-tool-fn parallel-fn inner-calls check-delimiters-fn]}]
  (let [changed-files-fn (fn changed-files-fn
                           ([] (changed-files-fn (:cwd cfg)))
                           ([dir]
                            (vec (:files (graph-changes/analyze {:root (str (or dir (:cwd cfg) "."))
                                                                 :mode :combined})))))
        read-range-fn (fn [path start-line end-line]
                        (call-tool-fn "read_file" {:path (str path)
                                                   :start_line (long start-line)
                                                   :end_line (long end-line)}))
        test-file-fn (fn [path]
                       (let [cwd (:cwd cfg)
                             ns-sym (symbol (path->test-ns path))
                             out (java.io.StringWriter.)
                             summary (run-in-host-ctx!
                                      (fn []
                                        (binding [*out* out
                                                  clj-test/*test-out* out]
                                          (ensure-cwd-classpath! cwd)
                                          (require-test-ns! cwd path ns-sym)
                                          (clj-test/run-tests ns-sym))))
                             ok? (and (zero? (:fail summary 0)) (zero? (:error summary 0)))]
                         (swap! inner-calls conj {:tool/name "repl_eval"
                                                  :tool/args {:action "test" :file (str path)}
                                                  :status (if ok? :ok :error)})
                         (assoc summary :status (if ok? :ok :error) :ns (str ns-sym) :output (str out))))
        graph-context-fn (fn graph-context-fn
                           ([sym] (graph-context-fn sym (:cwd cfg)))
                           ([sym dir]
                            (code-graph/query (str (or dir (:cwd cfg) "."))
                                              {:graph_op "context" :query (str sym)})))
        graph-callees-fn (fn graph-callees-fn
                           ([sym] (graph-callees-fn sym (:cwd cfg)))
                           ([sym dir]
                            (code-graph/query (str (or dir (:cwd cfg) "."))
                                              {:graph_op "callees" :query (str sym)})))
        search-and-read-fn (fn search-and-read-fn
                             ([pattern] (search-and-read-fn pattern (:cwd cfg) 4))
                             ([pattern dir] (search-and-read-fn pattern dir 4))
                             ([pattern dir limit]
                              (let [d (str (or dir (:cwd cfg) "."))
                                    sr (call-tool-fn "search" {:pattern (str pattern) :path d})
                                    text (str (or (:output sr) (:stdout sr) ""))
                                    paths (->> (str/split-lines text)
                                               (keep #(second (re-find #"^([^:\s]+\.[a-zA-Z0-9]+):\d+:" %)))
                                               distinct
                                               (take (max 1 (long limit)))
                                               vec)
                                    reads (if (seq paths)
                                            (into {}
                                                  (map vector paths
                                                       (parallel-fn paths #(call-tool-fn "read_file" {:path %}))))
                                            {})]
                                {:search sr :matched-files paths :files reads})))
        check-syntax-fn (fn [paths]
                          (mapv (fn [p]
                                  (if-not (fs/regular-file? (str p))
                                    {:path (str p) :ok? false :error "File not found"}
                                    (let [err (check-delimiters-fn (slurp (str p)))]
                                      {:path (str p) :ok? (nil? err) :error err})))
                                paths))]
    {'changed-files changed-files-fn
     'clip clip
     'file-outline file-outline
     'read-range read-range-fn
     'test-file test-file-fn
     'graph-context graph-context-fn
     'graph-callees graph-callees-fn
     'search-and-read search-and-read-fn
     'check-syntax check-syntax-fn}))
