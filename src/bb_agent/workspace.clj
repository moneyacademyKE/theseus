(ns bb-agent.workspace
  "The one working repo for a topic session that has no explicit `:cwd`.

   Topic sessions inherit the data home as their metadata cwd (session.clj's
   touch-metadata! fell back to config/home). tool.clj injects that cwd into
   every `beads` call, so without a single resolver here each topic session
   created its own orphan `.beads/tasks.edn` beside config.edn while the
   git-tracked repo store went stale. This is the seam that names the repo."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.edn :as edn]
            [clojure.string :as str]))

(defn- non-blank-path [p]
  (let [s (some-> p str str/trim)]
    (when (seq s) s)))

(defn- workspace-ish?
  "A path that already carries a bead store or a git dir is a real
   workspace, whatever else it may also be."
  [p]
  (or (fs/exists? (fs/path p ".beads"))
      (fs/exists? (fs/path p ".git"))))

(defn- repo-from-path [p]
  (when-let [s (non-blank-path p)]
    (let [start (fs/path s)]
      (some-> (->> (iterate fs/parent start)
                   (take-while some?)
                   (filter #(fs/exists? (fs/path % ".git")))
                   first)
              str))))

(defn- configured-cwd []
  (when-let [f (fs/file (str (config/home)) "config.edn")]
    (when (fs/exists? f)
      (try (:cwd (edn/read-string (slurp (str f))))
           (catch Exception _ nil)))))

(defn- usable-explicit-cwd [p home]
  (when-let [s (non-blank-path p)]
    (when (or (not= s home) (workspace-ish? s))
      s)))

(defn default-workspace
  "Explicit cfg `:cwd`, then configured `:cwd`, then `$PWD`'s git root, then
   the canonical checkout `<home>/theseus`, else the data home.

   Preserves an explicit non-home workspace path even when it is not a git
   repository (e.g. a CLI thread workspace directory); normalizes a bare data
   home that is not itself a workspace to the git repo so topic sessions do
   not mint orphan stores."
  ([] (default-workspace nil))
  ([cfg]
   (let [home (str (config/home))]
     (or (usable-explicit-cwd (:cwd cfg) home)
         (usable-explicit-cwd (configured-cwd) home)
         (repo-from-path (System/getProperty "user.dir"))
         (repo-from-path (fs/path home "theseus"))
         home))))

(defn resolve-repo-root
  "Explicit path wins, then $THESEUS_BEADS_REPO, then the git root of $PWD,
   then the working repo. An explicit data-home cwd (injected by tool.clj for
   topic sessions) that is not itself a workspace is normalized so no orphan
   store can be created there; a data home that IS the workspace keeps it."
  [explicit]
  (let [home (str (config/home))
        e (non-blank-path explicit)
        env (non-blank-path (System/getenv "THESEUS_BEADS_REPO"))]
    (cond
      (and e (or (not= e home) (workspace-ish? e))) e
      env env
      :else (or (repo-from-path (System/getProperty "user.dir"))
                (default-workspace)))))
