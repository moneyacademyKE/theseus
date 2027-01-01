(ns bb-agent.prefetch
  "Turn-0 deterministic context prefetcher (ADRs 0141, 0273, 0274).
   Before round 1 of a turn, extracts file paths, directory mentions (`src/`),
   qualified Clojure symbols (`ns/var`), namespaces (`foo.bar`), and uppercase
   code markers (`SEC-TODO`, `PERF-TODO`, `FIXME`) from `prompt`, then uses
   `bb-agent.code-graph` (impact/callers + transitive require BFS) and fast
   marker scans to pinpoint the exact relevant files even in 200+ file repos —
   with zero tool calls and zero overhead on ordinary chat."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.blood-file-list :as blood-file-list]
            [bb-agent.blood-file-search :as blood-file-search]
            [bb-agent.blood-prefetch-tokens :as blood-prefetch-tokens]
            [bb-agent.config :as config]
            [bb-agent.skill :as skill]
            [bb-agent.tool.file-io :as file-io]
            [bb-agent.tool.path :as tool-path]
            [clojure.string :as str]))

(def ^:private max-prefetch-files 16)
(def ^:private max-lines-per-file 450)
(def ^:private max-block-chars 48000)
(def ^:private max-skill-chars 8000)

(def ^:private path-token-re
  #"(?:^|[\s`\"'(\[,])([A-Za-z0-9_./-]+\.(?:clj|cljs|cljc|edn|md|rs|toml|sh|js|ts|css|html|json|txt|gleam|blood|erl|hrl|py|go|rb|ex|exs|c|h|cpp|hpp|sql|yaml|yml|zig|nim|java|kt|swift))(?=$|[\s`\"')\].,:;?!])")

(def ^:private dir-token-re
  #"(?:^|[\s`\"'(\[,])((?:src|test|scripts|docs|modules|web)(?:/[A-Za-z0-9_.-]+)*/)(?=$|[\s`\"')\].,:;?!])")

(def ^:private qualified-sym-re
  #"(?:^|[\s`\"'(\[,])([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+/[A-Za-z0-9_*!?<>+.-]+)(?=$|[\s`\"')\].,:;?!])")

(def ^:private ns-token-re
  #"(?:^|[\s`\"'(\[,])([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+)(?:/[A-Za-z0-9_*!?<>+.-]+)?(?=$|[\s`\"')\].,:;?!])")

(def ^:private marker-token-re
  #"\b((?:[A-Z]{2,8}-)?(?:TODO|FIXME|HACK|XXX))\b")

(defn- extract-prompt-tokens-clj
  "Pure Babashka reference scan: the five distinct, order-preserving token
   families `bb-agent.prefetch` needs from a prompt, via the five regexes above."
  [prompt]
  (let [s (str (or prompt ""))]
    {:paths (->> (re-seq path-token-re s)
                 (map second)
                 (remove #(or (str/starts-with? % "http") (str/includes? % "..")))
                 distinct
                 vec)
     :dirs (->> (re-seq dir-token-re s) (map second) distinct vec)
     :qsyms (->> (re-seq qualified-sym-re s) (map second) distinct vec)
     :nss (->> (re-seq ns-token-re s) (map second) distinct vec)
     :markers (->> (re-seq marker-token-re s) (map second) distinct (take 4) vec)}))

(defn extract-prompt-tokens
  "All five prompt token families in ONE pass: the native Blood cdylib when it
   can hand back a provably identical ASCII receipt, the pure Babashka regexes
   otherwise (absent library, runtime trap, capacity overflow, or any non-ASCII
   byte, on which the kernel abstains rather than guess)."
  [prompt]
  (if (blood-prefetch-tokens/ffi-available?)
    (let [native (blood-prefetch-tokens/extract-prompt-tokens prompt)]
      (if (map? native) native (extract-prompt-tokens-clj prompt)))
    (extract-prompt-tokens-clj prompt)))

(def ^:private text-exts #{"clj" "cljs" "cljc" "edn" "md" "rs" "toml" "sh" "js" "ts" "json" "txt" "gleam" "blood" "erl" "hrl" "py" "go" "rb" "ex" "exs" "c" "h" "cpp" "hpp" "sql" "yaml" "yml" "zig" "nim" "java" "kt" "swift"})

(defn- safe-readable-file? [p]
  (and (fs/regular-file? p)
       (not (tool-path/protected-secret-path? p))
       (not (tool-path/binary-file? p))))

(defn- rel-from-base [base p]
  (str (fs/relativize (fs/path base) p)))

(def ^:private blood-ignore-dirs #{".git" "node_modules"})

(def ^:private native-skipped-dir-names
  "Directory names the native `blood-file-search` kernel never descends into, and
   which the Turn-0 marker scan must therefore refuse to accelerate, so the
   Blood path can never silently scan a different file set than the Clojure one."
  #{"node_modules" "target" "dist" "build" "venv" "__pycache__" "coverage"
    "vendor" "hourly-release" "code-snapshots" "releases" "locks"})

(def ^:private marker-search-limit 20000)
;; The native `blood-file-search` kernel stops scanning files above 1 MB, while
;; the Clojure fallback slurps whatever it is handed. Rather than hope the two
;; agree, the native marker path refuses to run when any collected file is
;; larger than this cap, so the two doors always see the same byte budget.
(def ^:private marker-max-bytes 1048576)

(defn- collect-dir-files-clj [base dir-rel]
  (let [d (fs/path base dir-rel)]
    (when (fs/directory? d)
      (->> (file-seq (java.io.File. (str d)))
           (map #(fs/path (.getPath ^java.io.File %)))
           (filter (fn [p]
                     (and (safe-readable-file? p)
                          (contains? text-exts (str/lower-case (str (or (fs/extension p) ""))))
                          (not (str/includes? (str p) "/.git/"))
                          (not (str/includes? (str p) "/node_modules/")))))
           (sort-by str)
           (map #(rel-from-base base %))
           vec))))

(defn- native-coverage-ok? [rels]
  (every? (fn [r]
            (not-any? (fn [p]
                        (or (str/starts-with? p ".")
                            (contains? native-skipped-dir-names p)))
                      (str/split r #"/")))
          rels))

(defn- collect-dir-files-blood
  "Native `blood-file-list` walk (in-process FFI) returning the same sorted,
   base-relative vector `collect-dir-files-clj` produces, or nil when the native
   receipt cannot be proven equivalent (relative root, failed call, or a result
   set touching a directory the native search kernel would skip)."
  [base dir-rel]
  (let [d (fs/path base dir-rel)]
    (when (and (fs/absolute? d) (fs/directory? d))
      (let [res (try (blood-file-list/list-files!
                      (str d)
                      {:exts text-exts
                       :ignore-dirs blood-ignore-dirs
                       :no-follow-dir-symlinks? true})
                     (catch Throwable _e nil))]
        (when (:ok? res)
          (let [rels (->> (:files res)
                          (map fs/path)
                          (filter safe-readable-file?)
                          (sort-by str)
                          (map #(rel-from-base base %))
                          vec)]
            (when (native-coverage-ok? rels) rels)))))))

(defn- collect-dir-files [base dir-rel]
  (or (when (blood-file-list/ffi-available?)
        (collect-dir-files-blood base dir-rel))
      (collect-dir-files-clj base dir-rel)))

(defn- ns->candidate-paths [ns-str]
  (let [rel (str (str/replace (str/replace ns-str "." "/") "-" "_") ".clj")]
    [(str "src/" rel) (str "test/" rel)]))

(defn- extract-markers [prompt]
  (:markers (extract-prompt-tokens prompt)))

;; Pure Babashka reference scan: one pass, every marker tested per file. The
;; native door below must agree with it file-for-file or it is not used at all.
(defn- find-marker-files-clj [base markers]
  (when (seq markers)
    (let [files (collect-dir-files-clj base "src")
          hits (->> files
                    (filter (fn [rel]
                              (let [s (try (slurp (str (fs/path base rel))) (catch Exception _e ""))]
                                (some #(str/includes? s %) markers))))
                    vec)]
      {:total-scanned (count files)
       :markers markers
       :paths (vec (take max-prefetch-files hits))
       :exhaustive? (<= (count hits) max-prefetch-files)})))

(defn- native-hit->rel [base p]
  (when (and (string? p) (not (str/blank? p)))
    (rel-from-base base (fs/path p))))

(defn- marker-files-blood
  "Native in-process marker scan over `base/src` for each literal in `markers`,
   narrowed to `rels` so the result is exactly the file set the Clojure scan
   could have produced. Returns nil (never a partial answer) whenever the native
   receipt cannot be proven to have covered every collected file: a collected
   file whose name the native walker skips, one larger than `marker-max-bytes`,
   or a scan reporting fewer files than we depend on."
  [base rels markers]
  (let [rel-set (set rels)
        n (count rels)
        src-dir (str (fs/path base "src"))]
    (when (every? (fn [rel]
                    (let [name (last (str/split rel #"/"))
                          p (fs/path base rel)
                          sz (try (fs/size p) (catch Exception _e -1))]
                      (and (not (str/starts-with? name "."))
                           (pos? sz)
                           (<= sz marker-max-bytes))))
                  rels)
      (let [outcome
            (loop [ms (seq markers) acc (transient #{})]
              (if-let [[marker & rest-m] ms]
                (let [r (try (blood-file-search/search! src-dir marker
                                                        {:limit marker-search-limit
                                                         :max-bytes marker-max-bytes})
                             (catch Throwable _e nil))
                      scanned (long (or (get-in r [:data :files_scanned]) 0))
                      truncated? (true? (get-in r [:data :truncated]))]
                  (if (and (:ok? r) (>= scanned n) (not truncated?))
                    (recur rest-m
                           (reduce (fn [s m]
                                     (if-let [rel (native-hit->rel base (:path m))]
                                       (if (rel-set rel) (conj! s rel) s)
                                       s))
                                   acc
                                   (get-in r [:data :matches])))
                    ::native-abort))
                (persistent! acc)))]
        (when (set? outcome)
          (let [hits (filterv outcome rels)]
            {:total-scanned n
             :markers markers
             :paths (vec (take max-prefetch-files hits))
             :exhaustive? (<= (count hits) max-prefetch-files)}))))))

(defn- find-marker-files [base markers]
  (when (seq markers)
    (or (when (and (blood-file-list/ffi-available?)
                   (blood-file-search/ffi-available?))
          (when-let [rels (collect-dir-files-blood base "src")]
            (marker-files-blood base rels markers)))
        (find-marker-files-clj base markers))))

(defn- blooddb-codegraph-query [query]
  (try
    (when-let [q-fn (requiring-resolve 'bb-agent.blood-db-codegraph/query-context!)]
      (let [r (q-fn query)]
        (when (:ok? r) r)))
    (catch Exception e
      (binding [*out* *err*]
        (println "[prefetch] blooddb codegraph fallback skipped:" (.getMessage e)))
      nil)))

(defn- format-blooddb-impact [sym {:keys [vars callers callees affected]}]
  (let [lines (cond-> []
                (seq vars) (conj (str "vars: " (str/join ", " vars)))
                (seq callers) (conj (str "callers: " (str/join ", " callers)))
                (seq callees) (conj (str "callees: " (str/join ", " callees)))
                (seq affected) (conj (str "files: " (str/join ", " affected))))]
    (when (seq lines)
      (str "### CodeGraph impact (BloodDB): `" sym "`\n"
           (str/join "\n" lines)))))

(defn- resolve-graph-impact [base qsyms]
  (when (seq qsyms)
    (let [q-fn (try (requiring-resolve 'bb-agent.code-graph/query)
                    (catch Exception _e nil))
          blocks (volatile! [])
          paths (volatile! [])]
      (doseq [sym (take 3 qsyms)]
        (let [cg-out (when q-fn
                       (try
                         (let [r (q-fn base {:graph_op "impact" :query sym :budget_chars 2400})]
                           (when (= :ok (:status r))
                             (let [out (str (or (:output r) ""))]
                               (when-not (str/blank? out) out))))
                         (catch Exception e
                           (binding [*out* *err*]
                             (println "[prefetch] codegraph impact skipped:" (.getMessage e)))
                           nil)))]
          (if cg-out
            (do
              (vswap! blocks conj (str "### CodeGraph impact: `" sym "`\n" cg-out))
              (doseq [[_ fp] (re-seq #"\s((?:src|test)/[A-Za-z0-9_./-]+\.clj):\d+" cg-out)]
                (vswap! paths conj fp)))
            (when-let [bdb-res (blooddb-codegraph-query sym)]
              (when-let [blk (format-blooddb-impact sym bdb-res)]
                (vswap! blocks conj blk)
                (doseq [fp (:affected bdb-res)
                        :when (and (string? fp) (not (str/blank? fp)))]
                  (vswap! paths conj fp)))))))
      {:blocks @blocks :paths (vec (distinct @paths))})))

(defn- extract-requires-from-file [base rel]
  (try
    (let [s (slurp (str (fs/path base rel)))]
      (->> (re-seq #"\[([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+)\b" s)
           (map second)
           distinct
           vec))
    (catch Exception _e [])))

(defn- transitive-local-deps
  "BFS up to 5 hops along Clojure `:require` edges starting from `seed-paths`
   to locate deep dependency chains in large repos without scanning decoys."
  [base seed-paths max-files]
  (loop [queue (vec (filter #(str/ends-with? % ".clj") seed-paths))
         seen (set queue)
         acc []]
    (if (or (empty? queue) (>= (count acc) max-files))
      acc
      (let [cur (first queue)
            reqs (extract-requires-from-file base cur)
            next-files (->> reqs
                            (mapcat ns->candidate-paths)
                            (filter #(and (not (contains? seen %))
                                          (safe-readable-file? (fs/path base %))))
                            distinct
                            vec)]
        (recur (into (subvec queue 1) next-files)
               (into seen next-files)
               (into acc next-files))))))

(defn extract-prompt-paths
  "Extract up to `max-prefetch-files` existing, non-secret file paths referenced
   directly, via qualified symbols (CodeGraph impact), via namespaces/dirs, via
   transitive `:require` deps, or via uppercase markers (`SEC-TODO`, `FIXME`)."
  [prompt cwd]
  (when (and (string? prompt) (not (str/blank? prompt)))
    (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                   (System/getProperty "user.dir"))
          tokens (extract-prompt-tokens prompt)
          direct (:paths tokens)
          qsyms (:qsyms tokens)
          from-ns (mapcat ns->candidate-paths (:nss tokens))
          explicit (->> (concat direct from-ns)
                        distinct
                        (filter (fn [raw]
                                  (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path base raw))]
                                    (safe-readable-file? p))))
                        vec)
          impact-paths (:paths (resolve-graph-impact base qsyms))
          marker-paths (:paths (find-marker-files base (extract-markers prompt)))
          dep-paths (when (seq explicit)
                      (transitive-local-deps base explicit 10))
          from-dirs (->> (:dirs tokens)
                         (mapcat (fn [d]
                                   (let [fs* (collect-dir-files base d)]
                                     (when (<= (count fs*) 16) fs*)))))
          small-repo-files (when (or (seq explicit) (seq from-dirs))
                             (if (fs/directory? (fs/path base "src"))
                               (let [src-fs (collect-dir-files base "src")
                                     test-fs (take 4 (collect-dir-files base "test"))]
                                 (when (<= (count src-fs) 12)
                                   (concat src-fs test-fs)))
                               ;; Flat package repo (no src/ dir): include top-level text files if <= 12
                               (let [root-fs (->> (try (fs/list-dir (fs/path base))
                                                       (catch Exception e
                                                         (binding [*out* *err*]
                                                           (println "[prefetch] list-dir skipped:" (.getMessage e)))
                                                         []))
                                                  (filter (fn [p]
                                                            (and (safe-readable-file? p)
                                                                 (not= "AGENTS.md" (fs/file-name p))
                                                                 (contains? text-exts
                                                                            (str/lower-case (str (or (fs/extension p) "")))))))
                                                  (sort-by str)
                                                  (map #(rel-from-base base %))
                                                  vec)]
                                 (when (<= (count root-fs) 12)
                                   root-fs))))]
      (->> (concat explicit impact-paths marker-paths dep-paths from-dirs small-repo-files)
           distinct
           (take max-prefetch-files)
           vec))))

(defn- workspace-tree [base]
  (let [src-fs (collect-dir-files base "src")
        test-fs (collect-dir-files base "test")
        total (+ (count src-fs) (count test-fs))]
    (cond
      (zero? total) nil
      (<= total 36)
      (str "### Workspace files (" total ")\n"
           (str/join ", " (concat src-fs test-fs)))
      :else
      (str "### Workspace scale: " (count src-fs) " source files, " (count test-fs) " test files"))))

(defn- git-short-status [cwd]
  (when (and cwd (fs/exists? (fs/path cwd ".git")))
    (try
      (let [{:keys [exit out]}
            (proc/shell {:dir cwd :out :string :err :string :continue true}
                        "git" "status" "--short" "--branch")]
        (when (zero? (long (or exit 1)))
          (let [lines (take 15 (remove str/blank? (str/split-lines (str out))))]
            (when (seq lines)
              (str "### git status\n" (str/join "\n" lines))))))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "prefetch git status skipped: " (.getMessage e))))
        nil))))

(defn- preview-file
  ([cwd raw] (preview-file cwd raw nil))
  ([cwd raw session-id]
   (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path cwd raw))]
     (try
       (let [full-text (slurp (str p))
             lines (str/split-lines full-text)
             total (count lines)
             shown (take max-lines-per-file lines)
             body (str/join "\n" shown)]
         ;; Seed session read-before-overwrite state when the ENTIRE file is shown
         ;; on Turn 0 so write_file never falsely refuses a prefetched file.
         (when (and session-id (= (count shown) total))
           (file-io/mark-fully-read! session-id (str p) full-text))
         (str "### " raw " (" (count shown) "/" total " lines)\n" body))
       (catch Exception e
         (binding [*out* *err*]
           (println (str "prefetch read skipped for " raw ": " (.getMessage e))))
         nil)))))

(defn- codegraph-prefetch-hint [base paths]
  (let [clj-paths (filterv #(str/ends-with? (str %) ".clj") paths)]
    (when (seq clj-paths)
      (or
        (try
          (when-let [idx-fn (requiring-resolve 'bb-agent.code-graph/index)]
            (when-let [rec-fn (requiring-resolve 'bb-agent.code-graph/recommendations)]
              (let [g (idx-fn base)
                    ids (->> (:defs g)
                             (keep (fn [[id d]]
                                     (when (some #(str/ends-with? (str (:file d)) (str %)) clj-paths)
                                       id)))
                             (take 24)
                             vec)
                    tests (when (seq ids) (->> (rec-fn g ids) (map :file) distinct (take 5) vec))]
                (when (seq tests)
                  (str "### CodeGraph affected tests (Turn-0)\n"
                       (str/join "\n" (map #(str "- " %) tests)))))))
          (catch Exception e
            (binding [*out* *err*]
              (println "[prefetch] codegraph hint skipped:" (.getMessage e)))
            nil))
        (let [query (->> clj-paths
                         (take 3)
                         (map #(-> (str %)
                                   (str/replace #"^(?:src|test)/" "")
                                   (str/replace #"\.clj$" "")
                                   (str/replace "/" ".")
                                   (str/replace "_" "-")))
                         (str/join " "))
              bdb-res (blooddb-codegraph-query query)
              affected (vec (remove str/blank? (map str (:affected bdb-res))))
              bdb-tests (->> affected
                             (filter #(or (str/starts-with? % "test/")
                                          (str/ends-with? % "_test.clj")))
                             distinct
                             (take 5)
                             vec)
              path-set (set clj-paths)
              related (->> affected
                           (remove path-set)
                           distinct
                           (take 5)
                           vec)]
          (cond
            (seq bdb-tests)
            (str "### CodeGraph affected tests (Turn-0, BloodDB)\n"
                 (str/join "\n" (map #(str "- " %) bdb-tests)))

            (seq related)
            (str "### CodeGraph related files (Turn-0, BloodDB)\n"
                 (str/join "\n" (map #(str "- " %) related)))))))))

(defn- project-agents-guide [base]
  (let [agents-p (fs/path base "AGENTS.md")
        home-str (try (str (fs/canonicalize (config/home))) (catch Exception _e (str (config/home))))
        base-str (try (str (fs/canonicalize base)) (catch Exception _e (str base)))]
    (when (and (not= base-str home-str)
               (safe-readable-file? agents-p))
      (try
        (let [raw (str/trim (slurp (str agents-p)))]
          (when-not (str/blank? raw)
            (let [capped (if (> (count raw) 4000) (str (subs raw 0 4000) "\n…[truncated]") raw)]
              (str "### Project AGENTS.md\n" capped))))
        (catch Exception e
          (binding [*out* *err*]
            (println "[prefetch] AGENTS.md read skipped:" (.getMessage e)))
          nil)))))

(defn- matched-skill-blocks [prompt paths]
  (try
    (let [matched (skill/match-skills-for-context prompt paths)]
      (when (seq matched)
        (mapv (fn [sk]
                (let [body (str/trim (str (or (:body sk) "")))
                      capped (if (> (count body) max-skill-chars)
                               (str (subs body 0 max-skill-chars) "\n…[truncated]")
                               body)]
                  (str "### Active Skill: " (:name sk) "\n" capped)))
              matched)))
    (catch Exception e
      (binding [*out* *err*]
        (println "[prefetch] skill match skipped:" (.getMessage e)))
      nil)))

(defn prefetch-block
  "Build a bounded Turn-0 prefetch block using CodeGraph impact, transitive
   require chains, marker scans, explicit file mentions, external project
   `AGENTS.md`, and matched skill bodies — or nil when nothing applies
   (zero overhead on ordinary chat). When `session-id` is supplied, full-file
   previews are recorded via `file-io/mark-fully-read!`."
  ([prompt cwd] (prefetch-block prompt cwd nil))
  ([prompt cwd session-id]
   (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                  (System/getProperty "user.dir"))
         qsyms (:qsyms (extract-prompt-tokens prompt))
         impact (resolve-graph-impact base qsyms)
         marker-res (find-marker-files base (extract-markers prompt))
         marker-note (when (and marker-res (:exhaustive? marker-res))
                       (str "### Exhaustive marker scan (" (str/join ", " (:markers marker-res))
                            "): scanned ALL " (:total-scanned marker-res)
                            " files in src/ and found EXACTLY " (count (:paths marker-res))
                            " matching file(s) shown below — NO other files match (do NOT run `search`)."))
         paths (extract-prompt-paths prompt base)
         agents-doc (project-agents-guide base)
         skill-docs (matched-skill-blocks prompt paths)]
     (when (or (seq paths) (seq (:blocks impact)) agents-doc (seq skill-docs))
       (let [parts (keep identity
                         (concat [(git-short-status base)
                                  agents-doc
                                  (workspace-tree base)
                                  marker-note]
                                 skill-docs
                                 (:blocks impact)
                                 [(codegraph-prefetch-hint base paths)]
                                 (map #(preview-file base % session-id) paths)))
             raw (str "## TURN-0 PREFETCH (COMPLETE ground truth as of Turn 0 — do NOT run read_file/ls/shell to re-read files shown in full below)\n\n"
                      (str/join "\n\n" parts))]
         (if (> (count raw) max-block-chars)
           (str (subs raw 0 max-block-chars) "\n…[prefetch truncated]")
           raw))))))
