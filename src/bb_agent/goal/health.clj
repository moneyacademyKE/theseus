(ns bb-agent.goal.health
  "Read-only graveyard telemetry for `<home>/goals/*` workspaces (from the
   2026-12-13 goal system autopsy). Surfaces missing/unborn git repos,
   uncaught watcher crashes in watch.log/watch.err, and split-brain halt
   records so `bb doctor` catches runtime wreckage before it piles up."
  (:require [babashka.fs :as fs]
            [bb-agent.goal.git :as ggit]
            [clojure.string :as str]))

(def ^:private crash-re
  #"(?:NullPointerException|ExceptionInfo|----- Error -----|clojure\.lang\.\w+Exception)")

(defn- watcher-crashed? [ws]
  (boolean
   (some (fn [fname]
           (let [p (fs/path ws fname)]
             (when (fs/regular-file? p)
               (try (boolean (re-find crash-re (slurp (str p))))
                    (catch Exception _ false)))))
         ["watch.log" "watch.err"])))

(defn- split-halt? [ws]
  (let [bundle? (fs/regular-file? (fs/path ws "logs" "halt-bundle.edn"))
        run-log (fs/path ws "run.log")
        run-halt? (when (fs/regular-file? run-log)
                    (try (boolean (re-find #"HALT:" (slurp (str run-log))))
                         (catch Exception _ false)))]
    (boolean (and bundle? (not run-halt?)))))

(defn audit-goals
  "Scan every workspace directory under `goals-root`. Returns pure data:
   {:total n :missing-git [...] :watcher-crashes [...] :split-halt [...] :healthy? bool}."
  [goals-root]
  (let [dirs (if (and goals-root (fs/directory? goals-root))
               (->> (fs/list-dir goals-root)
                    (filter fs/directory?)
                    (remove #(str/starts-with? (str (fs/file-name %)) "."))
                    (sort-by str)
                    vec)
               [])
        rows (mapv (fn [d]
                     (let [s (str d)
                           nm (str (fs/file-name d))]
                       {:name nm
                        :missing-git? (not (and (ggit/git-repo? s) (ggit/has-head? s)))
                        :watcher-crash? (watcher-crashed? s)
                        :split-halt? (split-halt? s)}))
                   dirs)
        missing-git (mapv :name (filter :missing-git? rows))
        watcher-crashes (mapv :name (filter :watcher-crash? rows))
        split-halt (mapv :name (filter :split-halt? rows))]
    {:total (count dirs)
     :missing-git missing-git
     :watcher-crashes watcher-crashes
     :split-halt split-halt
     :healthy? (and (empty? missing-git)
                    (empty? watcher-crashes)
                    (empty? split-halt))}))

(defn format-health
  "One-line summary suitable for `bb doctor`."
  [{:keys [total missing-git watcher-crashes split-halt healthy?]}]
  (if healthy?
    (str "All " total " goal workspace(s) healthy (git HEAD present, no watcher crashes, no split halts)")
    (str total " goal workspace(s): "
         "missing-git=" (count missing-git)
         ", watcher-crashes=" (count watcher-crashes)
         ", split-halt=" (count split-halt))))
