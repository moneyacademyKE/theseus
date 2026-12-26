(ns bb-agent.prefetch
  "Turn-0 deterministic context prefetcher (ADRs 0141, 0273).
   Before round 1 of a turn, extracts file paths, directory mentions (`src/`,
   `src/foo/`), and Clojure namespaces (`foo.bar`) named in the user's prompt
   (zero LLM calls), skips protected secret paths, and builds a bounded context
   block (git status + compact workspace file tree + file contents) so the agent
   starts grounded with zero recon tool calls."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.tool.path :as tool-path]
            [clojure.string :as str]))

(def ^:private max-prefetch-files 12)
(def ^:private max-lines-per-file 80)
(def ^:private max-block-chars 12000)

(def ^:private path-token-re
  #"(?:^|[\s`\"'(\[,])([A-Za-z0-9_./-]+\.(?:clj|cljs|cljc|edn|md|rs|toml|sh|js|ts|css|html|json|txt))(?=$|[\s`\"')\].,:;?!])")

(def ^:private dir-token-re
  #"(?:^|[\s`\"'(\[,])((?:src|test|scripts|docs|modules|web)(?:/[A-Za-z0-9_.-]+)*/)(?=$|[\s`\"')\].,:;?!])")

(def ^:private ns-token-re
  #"(?:^|[\s`\"'(\[,])([a-z][a-z0-9_-]*(?:\.[a-z][a-z0-9_-]*)+)(?:/[A-Za-z0-9_*!?<>+.-]+)?(?=$|[\s`\"')\].,:;?!])")

(def ^:private text-exts #{"clj" "cljs" "cljc" "edn" "md" "rs" "toml" "sh" "js" "ts" "json" "txt"})

(defn- safe-readable-file? [p]
  (and (fs/regular-file? p)
       (not (tool-path/protected-secret-path? p))
       (not (tool-path/binary-file? p))))

(defn- rel-from-base [base p]
  (str (fs/relativize (fs/path base) p)))

(defn- collect-dir-files [base dir-rel]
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

(defn- ns->candidate-paths [ns-str]
  (let [rel (str (str/replace (str/replace ns-str "." "/") "-" "_") ".clj")]
    [(str "src/" rel) (str "test/" rel)]))

(defn extract-prompt-paths
  "Extract up to `max-prefetch-files` existing, non-secret file paths referenced
   directly, via directory mentions (`src/foo/`), or via Clojure namespaces
   (`foo.bar`) in `prompt` under `cwd`."
  [prompt cwd]
  (when (and (string? prompt) (not (str/blank? prompt)))
    (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                   (System/getProperty "user.dir"))
          direct (->> (re-seq path-token-re prompt)
                      (map second)
                      (remove #(or (str/starts-with? % "http") (str/includes? % ".."))))
          from-ns (->> (re-seq ns-token-re prompt)
                       (map second)
                       (mapcat ns->candidate-paths))
          from-dirs (->> (re-seq dir-token-re prompt)
                         (map second)
                         distinct
                         (mapcat #(collect-dir-files base %)))
          ;; If any test file or src file was named in a small repo (<=16 files),
          ;; include sibling src/ files so 3-bug hunts have full Turn-0 visibility.
          explicit (->> (concat direct from-ns)
                        distinct
                        (filter (fn [raw]
                                  (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path base raw))]
                                    (safe-readable-file? p))))
                        vec)
          small-repo-files (when (and (or (seq explicit) (seq from-dirs))
                                      (fs/directory? (fs/path base "src")))
                             (let [src-fs (collect-dir-files base "src")
                                   test-fs (take 4 (collect-dir-files base "test"))]
                               (when (<= (count src-fs) 12)
                                 (concat src-fs test-fs))))]
      (->> (concat explicit from-dirs small-repo-files)
           distinct
           (take max-prefetch-files)
           vec))))

(defn- workspace-tree [base]
  (let [files (->> (concat (collect-dir-files base "src")
                           (collect-dir-files base "test"))
                   distinct
                   (take 40)
                   vec)]
    (when (seq files)
      (str "### Workspace files (" (count files) ")\n"
           (str/join ", " files)))))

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

(defn- preview-file [cwd raw]
  (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path cwd raw))]
    (try
      (let [lines (str/split-lines (slurp (str p)))
            total (count lines)
            shown (take max-lines-per-file lines)
            body (str/join "\n" shown)]
        (str "### " raw " (" (count shown) "/" total " lines)\n" body))
      (catch Exception e
        (binding [*out* *err*]
          (println (str "prefetch read skipped for " raw ": " (.getMessage e))))
        nil))))

(defn- codegraph-prefetch-hint [base paths]
  (let [clj-paths (filterv #(str/ends-with? (str %) ".clj") paths)]
    (when (seq clj-paths)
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
          nil)))))

(defn prefetch-block
  "Build a bounded Turn-0 prefetch block for files/dirs/namespaces named in
   `prompt`, or nil when nothing in the workspace is referenced (zero overhead
   on ordinary chat)."
  [prompt cwd]
  (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                 (System/getProperty "user.dir"))
        paths (extract-prompt-paths prompt base)]
    (when (seq paths)
      (let [parts (keep identity
                        (concat [(git-short-status base)
                                 (workspace-tree base)
                                 (codegraph-prefetch-hint base paths)]
                                (map #(preview-file base %) paths)))
            raw (str "## TURN-0 PREFETCH (COMPLETE ground truth as of Turn 0 — do NOT run read_file/ls/shell to re-read files shown in full below)\n\n"
                     (str/join "\n\n" parts))]
        (if (> (count raw) max-block-chars)
          (str (subs raw 0 max-block-chars) "\n…[prefetch truncated]")
          raw)))))
