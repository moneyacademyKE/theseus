(ns bb-agent.goal.health
  "Read-only graveyard telemetry for `<home>/goals/*` workspaces (from the
   2026-12-13 goal system autopsy). Surfaces missing/unborn git repos,
   uncaught watcher crashes in watch.log/watch.err, and split-brain halt
   records so `bb doctor` catches runtime wreckage before it piles up.

   Hot-path performance (ADR 0125): `git-head-present?` inspects `.git/HEAD`
   and `packed-refs` directly on disk with zero `git` subprocess forks."
  (:require [babashka.fs :as fs]
            [clojure.string :as str]))

(def ^:private crash-re
  #"(?:NullPointerException|ExceptionInfo|----- Error -----|clojure\.lang\.\w+Exception)")

(def ^:private sha-re #"^[0-9a-fA-F]{40,64}$")

(defn- resolve-git-dir
  "Resolve the actual `.git` metadata directory for `ws` (handles both normal
   `.git/` directories and `.git` gitdir files used by worktrees/submodules)."
  [ws]
  (let [dot-git (fs/path ws ".git")]
    (cond
      (fs/directory? dot-git) dot-git
      (fs/regular-file? dot-git)
      (try
        (let [line (str/trim (slurp (str dot-git)))]
          (when (str/starts-with? line "gitdir:")
            (let [raw (str/trim (subs line 7))
                  p (fs/path raw)
                  resolved (if (fs/absolute? p) p (fs/normalize (fs/path ws p)))]
              (when (fs/directory? resolved) resolved))))
        (catch Exception e
          (binding [*out* *err*]
            (println "[goal.health] gitdir read failed:" (str dot-git) (.getMessage e)))
          nil))
      :else nil)))

(defn- ref-exists-in-packed? [git-dir ref-path]
  (let [packed (fs/path git-dir "packed-refs")]
    (when (fs/regular-file? packed)
      (try
        (boolean
         (some (fn [line]
                 (and (not (str/starts-with? line "#"))
                      (not (str/starts-with? line "^"))
                      (let [parts (str/split (str/trim line) #"\s+" 2)]
                        (and (= 2 (count parts)) (= ref-path (second parts))))))
               (str/split-lines (slurp (str packed)))))
        (catch Exception _ false)))))

(defn git-head-present?
  "Zero-subprocess check: true iff `ws` has a valid `.git` directory/file
   whose HEAD resolves to a real commit (loose ref, packed ref, or detached SHA)."
  [ws]
  (boolean
   (when-let [git-dir (resolve-git-dir ws)]
     (let [head-file (fs/path git-dir "HEAD")]
       (when (fs/regular-file? head-file)
         (try
           (let [head (str/trim (slurp (str head-file)))]
             (cond
               (re-matches sha-re head) true
               (str/starts-with? head "ref:")
               (let [ref-path (str/trim (subs head 4))
                     commondir-file (fs/path git-dir "commondir")
                     common-dir (if (fs/regular-file? commondir-file)
                                  (let [c (str/trim (slurp (str commondir-file)))
                                        cp (fs/path c)]
                                    (if (fs/absolute? cp) cp (fs/normalize (fs/path git-dir cp))))
                                  git-dir)]
                 (or (fs/regular-file? (fs/path git-dir ref-path))
                     (fs/regular-file? (fs/path common-dir ref-path))
                     (ref-exists-in-packed? git-dir ref-path)
                     (and (not= common-dir git-dir)
                          (ref-exists-in-packed? common-dir ref-path))))
               :else false))
           (catch Exception _ false)))))))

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
                        :missing-git? (not (git-head-present? s))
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
