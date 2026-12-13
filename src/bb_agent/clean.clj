(ns bb-agent.clean
  "Prune the release artifact directory by version.

  The rule: keep the newest N releases (default 2 -- the current tag and its
  predecessor), keep every file that carries no version at all (toolchain blobs,
  pods), and move the rest into a sibling .trash/<date>-build-prune/. Nothing is
  deleted: a bad decision costs a copy back, not a rebuild. The trash lives
  beside the artifacts on purpose -- fs/move then degrades to a rename instead of
  a multi-gigabyte copy.

  Pure core, thin shell: plan decides from data, -main does the moving."
  (:require [babashka.fs :as fs]
            [babashka.process :as process]
            [clojure.string :as str]))

(def version-pattern #"v?(\d+\.\d+\.\d+)")

(def ^:private eat (java.time.ZoneId/of "Africa/Nairobi"))

(defn artifact-version
  "The X.Y.Z carried by an artifact filename, or nil when the file carries no
  version. An unversioned file is toolchain, not a release, so it is never
  prunable."
  [fname]
  (some-> (re-find version-pattern (str fname)) second))

(defn- version-key [v]
  (when-let [[_ major minor patch] (some->> v (re-find #"^(\d+)\.(\d+)\.(\d+)$"))]
    (mapv parse-long [major minor patch])))

(defn newest-first
  "Release versions, newest first. Numeric on every component, so 1.100.0
  outranks 1.99.0 -- the lexical answer would be wrong here."
  [versions]
  (->> versions
       (filter version-key)
       distinct
       (sort-by version-key)
       reverse
       vec))

(defn plan
  "Decide what stays and what parks. Pure.

  files   - seq of {:name string :bytes int} as found in the artifact directory
  current - current release version, with or without the leading v; nil if unknown
  opts    - {:keep n}: how many versions to keep, counting the newest present
            (default 2 = the current tag plus its predecessor)

  Returns {:keep [...] :park [...] :keep-versions [...] :park-versions [...]
  :park-bytes n}. The current version is always kept, and an unversioned file is
  never parked, whatever :keep says."
  [files current {:keys [keep] :or {keep 2}}]
  (let [keep          (max 1 (long (or keep 2)))
        files         (vec files)
        current       (artifact-version (str current))
        versions      (newest-first (map (comp artifact-version :name) files))
        head          (vec (take keep versions))
        keep-versions (newest-first (cond-> head
                                      (and current (not (some #{current} head)))
                                      (conj current)))
        kept          (set keep-versions)
        parkable?     (fn [{:keys [name]}]
                        (let [v (artifact-version name)]
                          (boolean (and v (not (contains? kept v))))))
        parked        (filterv parkable? files)]
    {:keep          (filterv (complement parkable?) files)
     :park          parked
     :keep-versions keep-versions
     :park-versions (newest-first (map (comp artifact-version :name) parked))
     :park-bytes    (reduce + 0 (map #(long (or (:bytes %) 0)) parked))}))

(def ^:private usage
  "usage: bb clean [--dry-run] [--keep N] [--build-dir DIR] [--trash-dir DIR]
                  [--repo DIR] [--current-tag VERSION]

  Defaults: --keep 2, --build-dir $HOME/Theseus/build (where bb release-assets
  writes), --trash-dir <build-dir>/../.trash/<today>-build-prune, current tag
  from `git describe --tags --abbrev=0` in --repo (default: here).")

(defn parse-args
  "Split command line arguments into an options map. An unknown flag is reported,
  never silently ignored -- a typo must not look like a successful sweep."
  [args]
  (loop [[a & more :as all] (seq args) opts {:keep 2}]
    (cond
      (nil? all)            opts
      (= a "--dry-run")     (recur (seq more) (assoc opts :dry-run true))
      (= a "--keep")        (recur (seq (rest more)) (assoc opts :keep (parse-long (str (first more)))))
      (= a "--build-dir")   (recur (seq (rest more)) (assoc opts :build-dir (str (first more))))
      (= a "--trash-dir")   (recur (seq (rest more)) (assoc opts :trash-dir (str (first more))))
      (= a "--repo")        (recur (seq (rest more)) (assoc opts :repo (str (first more))))
      (= a "--current-tag") (recur (seq (rest more)) (assoc opts :current-tag (str (first more))))
      :else                 (assoc opts :unknown (str a)))))

(defn human-bytes [n]
  (let [n (long (or n 0))]
    (cond
      (< n 1024)                     (str n " B")
      (< n (* 1024 1024))            (format "%.1f KB" (/ n 1024.0))
      (< n (* 1024 1024 1024))       (format "%.1f MB" (/ n (* 1024.0 1024.0)))
      :else                          (format "%.2f GB" (/ n (* 1024.0 1024.0 1024.0))))))

(defn- home []
  (or (System/getenv "HOME") (System/getenv "USERPROFILE") (System/getProperty "user.home")))

(defn- default-build-dir []
  (fs/file (home) "Theseus" "build"))

(defn- git-current-tag [repo]
  (let [{:keys [exit out]} (process/shell {:dir (str repo) :out :string :err :string :continue true}
                                          "git" "describe" "--tags" "--abbrev=0")]
    (when (zero? exit)
      (let [tag (str/trim (str out))]
        (when (seq tag) tag)))))

(defn- build-files [build-dir]
  (->> (fs/list-dir build-dir)
       (filter fs/regular-file?)
       (mapv (fn [f] {:name (str (fs/file-name f)) :bytes (fs/size f)}))))

(defn- today [] (str (java.time.LocalDate/now eat)))

(defn- move-one!
  "Move one artifact into the trash directory. A name already there is left
  alone: the trash is a record of what happened, not a buffer to overwrite."
  [build-dir trash-dir {:keys [name]}]
  (let [dest (fs/file trash-dir name)]
    (if (fs/exists? dest)
      :already-there
      (do (fs/create-dirs trash-dir)
          (fs/move (fs/file build-dir name) dest)
          :moved))))

(defn- append-manifest! [trash-dir {:keys [current keep moved bytes]}]
  (fs/create-dirs trash-dir)
  (spit (str (fs/file trash-dir "MANIFEST.md"))
        (str "\n## " (java.time.ZonedDateTime/now eat) "\n\n"
             "- current tag: " (or current "unknown") "\n"
             "- versions kept: " (str/join ", " keep) "\n"
             "- moved: " (count moved) " file(s), " (human-bytes bytes) "\n\n"
             (str/join "\n" (map #(str "- " %) moved))
             "\n")
        :append true))

(defn -main
  "Prune the artifact directory. Returns 0 on success, 2 on a bad invocation.
  Never deletes anything; --dry-run prints the plan and touches nothing."
  [& args]
  (let [opts (parse-args args)]
    (if-let [bad (:unknown opts)]
      (do (println (str "bb clean: unknown argument " bad))
          (println usage)
          2)
      (let [build-dir (if-let [d (:build-dir opts)] (fs/absolutize d) (default-build-dir))
            trash-dir (if-let [d (:trash-dir opts)]
                        (fs/absolutize d)
                        (fs/file (fs/parent (fs/absolutize build-dir)) ".trash" (str (today) "-build-prune")))
            current   (or (:current-tag opts)
                          (git-current-tag (or (:repo opts) ".")))]
        (if-not (fs/exists? build-dir)
          (do (println (str "bb clean: no artifact directory at " build-dir " -- nothing to prune"))
              0)
          (let [files    (build-files build-dir)
                decision (plan files current opts)
                parked   (:park decision)]
            (println (str "build: " (count files) " file(s) at " build-dir
                          " | current " (or current "unknown")
                          " | keeping " (count (:keep decision)) " file(s)"
                          (when (seq (:keep-versions decision))
                            (str " (" (str/join ", " (:keep-versions decision)) ")"))))
            (cond
              (empty? parked)
              (do (println "bb clean: nothing to park -- the artifact directory is already within budget")
                  0)

              (:dry-run opts)
              (do (doseq [{:keys [name bytes]} parked]
                    (println (str "would park  " name "  (" (human-bytes bytes) ")")))
                  (println (str "dry run: " (count parked) " file(s), "
                                (human-bytes (:park-bytes decision)) " untouched"))
                  0)

              :else
              (let [moved (->> parked
                               (keep (fn [{:keys [name] :as f}]
                                       (when (= :moved (move-one! build-dir trash-dir f)) name)))
                               vec)]
                (append-manifest! trash-dir {:current current
                                             :keep (:keep-versions decision)
                                             :moved moved
                                             :bytes (:park-bytes decision)})
                (println (str "parked " (count moved) " file(s), "
                              (human-bytes (:park-bytes decision)) " -> " trash-dir))
                (println (str "kept " (count (:keep decision)) " file(s); nothing was deleted"))
                0))))))))
