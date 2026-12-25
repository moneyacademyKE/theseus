(ns bb-agent.prefetch
  "Turn-0 deterministic context prefetcher (ADR 0141).
   Before round 1 of a turn, extracts file paths explicitly named in the user's
   prompt (zero LLM calls), skips protected secret paths, and builds a bounded
   context block (git status --short + mentioned file slices) so the agent
   starts grounded without burning 3-5 orientation tool calls."
  (:require [babashka.fs :as fs]
            [babashka.process :as proc]
            [bb-agent.tool.path :as tool-path]
            [clojure.string :as str]))

(def ^:private max-prefetch-files 4)
(def ^:private max-lines-per-file 45)
(def ^:private max-block-chars 4000)

(def ^:private path-token-re
  #"(?:^|[\s`\"'(\[,])([A-Za-z0-9_./-]+\.(?:clj|cljs|cljc|edn|md|rs|toml|sh|js|ts|css|html|json|txt))(?=$|[\s`\"')\].,:;?!])")

(defn extract-prompt-paths
  "Extract up to `max-prefetch-files` existing, non-secret relative or absolute
   file paths explicitly referenced in `prompt` under `cwd`."
  [prompt cwd]
  (when (and (string? prompt) (not (str/blank? prompt)))
    (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                   (System/getProperty "user.dir"))]
      (->> (re-seq path-token-re prompt)
           (map second)
           (remove #(or (str/starts-with? % "http")
                        (str/includes? % "..")))
           distinct
           (filter (fn [raw]
                     (let [p (if (fs/absolute? raw) (fs/path raw) (fs/path base raw))]
                       (and (fs/regular-file? p)
                            (not (tool-path/protected-secret-path? p))
                            (not (tool-path/binary-file? p))))))
           (take max-prefetch-files)
           vec))))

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
  "Build a bounded Turn-0 prefetch block for files explicitly named in `prompt`,
   or nil when no existing non-secret files are referenced (zero overhead on
   ordinary chat)."
  [prompt cwd]
  (let [base (or (when (and (string? cwd) (not (str/blank? cwd))) cwd)
                 (System/getProperty "user.dir"))
        paths (extract-prompt-paths prompt base)]
    (when (seq paths)
      (let [parts (keep identity
                        (concat [(git-short-status base)
                                 (codegraph-prefetch-hint base paths)]
                                (map #(preview-file base %) paths)))
            raw (str "## TURN-0 PREFETCH (deterministic, zero tool calls)\n\n"
                     (str/join "\n\n" parts))]
        (if (> (count raw) max-block-chars)
          (str (subs raw 0 max-block-chars) "\n…[prefetch truncated]")
          raw)))))
