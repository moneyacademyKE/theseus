(ns bb-agent.workspace
  "The one working repo for a topic session that has no explicit `:cwd`.

   Topic sessions inherit the data home as their metadata cwd (session.clj's
   touch-metadata! fell back to config/home). tool.clj injects that cwd into
   every `beads` call, so without a single resolver here each topic session
   created its own orphan `.beads/tasks.edn` beside config.edn while the
   git-tracked repo store went stale. This is the seam that names the repo."
  (:require [babashka.fs :as fs]
            [bb-agent.config :as config]
            [clojure.edn :as edn]))

(defn- repo-from-path [p]
  (when p
    (let [start (fs/path (str p))]
      (->> (iterate fs/parent start)
           (take-while some?)
           (filter #(fs/exists? (fs/path % ".git")))
           first
           str))))

(defn- configured-cwd []
  (when-let [f (fs/file (str (config/home)) "config.edn")]
    (when (fs/exists? f)
      (try (:cwd (edn/read-string (slurp (str f))))
           (catch Exception _ nil)))))

(defn default-workspace
  "Explicit cfg `:cwd`, then configured `:cwd`, then `$PWD`'s git root, then
   the canonical checkout `<home>/theseus`, else the data home."
  ([] (default-workspace nil))
  ([cfg]
   (or (repo-from-path (:cwd cfg))
       (repo-from-path (configured-cwd))
       (repo-from-path (System/getProperty "user.dir"))
       (repo-from-path (str (config/home) "theseus"))
       (str (config/home)))))

(defn- workspace-ish?
  "A path that already carries a bead store or a git dir is a real
   workspace, whatever else it may also be."
  [p]
  (or (fs/exists? (fs/path p ".beads"))
      (fs/exists? (fs/path p ".git"))))

(defn resolve-repo-root
  "Explicit path wins, then $THESEUS_BEADS_REPO, then the git root of $PWD,
   then the working repo. An explicit data-home cwd (injected by tool.clj for
   topic sessions) that is not itself a workspace is normalized so no orphan
   store can be created there; a data home that IS the workspace keeps it."
  [explicit]
  (let [home (str (config/home))
        e (not-empty (str explicit))
        env (not-empty (str (System/getenv "THESEUS_BEADS_REPO")))]
    (cond
      (and e (or (not= e home) (workspace-ish? e))) e
      env env
      :else (or (repo-from-path (System/getProperty "user.dir"))
                (default-workspace)))))
