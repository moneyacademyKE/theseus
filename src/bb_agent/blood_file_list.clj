(ns bb-agent.blood-file-list
  "Babashka adapter over the native Blood `blood-file-list` directory-walk
  kernel, with a graceful pure-Babashka `fs/glob` fallback when the native
  binary is absent."
  (:require [bb-agent.blood-bin :as blood-bin]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_FILE_LIST_BIN")
(def default-timeout-ms 15000)

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-file-list"))

(defn resolve-bin
  "Precedence: (:bin opts) > BLOOD_FILE_LIST_BIN > ~/.local/bin/blood-file-list."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn available?
  "True when the resolved `blood-file-list` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn- normalize-exts [{:keys [ext exts]}]
  (->> (concat (when ext [ext]) exts)
       (map #(str/lower-case (str/trim (str (or % "")))))
       (remove str/blank?)
       (map #(if (str/starts-with? % ".") % (str "." %)))
       distinct
       vec))

(defn- matches-exts? [fname norm-exts]
  (or (empty? norm-exts)
      (let [low (str/lower-case fname)]
        (boolean (some #(str/ends-with? low %) norm-exts)))))

(defn- ignored-ancestor? [root-path p ignore-set]
  (when (seq ignore-set)
    (let [rel (str (fs/relativize root-path p))
          parts (str/split rel #"[/\\]")]
      (boolean (some ignore-set (butlast parts))))))

(defn- fallback-list-files! [dir {:keys [ignore-dirs max no-follow-dir-symlinks?] :as opts}]
  (let [root (str dir)
        root-path (fs/path root)
        norm-exts (normalize-exts opts)
        ignore-set (set (map str ignore-dirs))
        max-n (when max (long (clojure.core/max 0 max)))]
    (cond
      (not (fs/exists? root-path))
      {:ok? true :engine :babashka :files [] :count 0}

      (fs/regular-file? root-path)
      (let [files (if (matches-exts? (str (fs/file-name root-path)) norm-exts)
                    [root]
                    [])
            files (if max-n (vec (take max-n files)) files)]
        {:ok? true :engine :babashka :files files :count (count files)})

      :else
      (let [files (->> (fs/glob root "**" {:hidden true
                                           :follow-links (not no-follow-dir-symlinks?)})
                       (filter fs/regular-file?)
                       (remove #(ignored-ancestor? root-path % ignore-set))
                       (filter #(matches-exts? (str (fs/file-name %)) norm-exts))
                       (map str)
                       distinct
                       sort
                       (#(if max-n (take max-n %) %))
                       vec)]
        {:ok? true :engine :babashka :files files :count (count files)}))))

(defn- build-cmd [bin dir {:keys [ignore-dirs max no-follow-dir-symlinks?] :as opts}]
  (let [norm-exts (normalize-exts opts)]
    (cond-> [bin]
      (seq ignore-dirs) (into (mapcat (fn [d] ["--ignore" (str d)]) (sort (distinct (map str ignore-dirs)))))
      (seq norm-exts) (into (mapcat (fn [e] ["--ext" e]) norm-exts))
      max (into ["--max" (str (long (clojure.core/max 0 max)))])
      no-follow-dir-symlinks? (conj "--no-follow-dir-symlinks")
      true (conj (str dir)))))

(defn list-files!
  "List regular files under `dir`, sorted and deduplicated.
  Returns `{:ok? true :engine (:blood|:babashka) :files [...] :count N}` or
  `{:ok? false :engine :blood :error ...}` on native failure.
  Opts: `:bin`, `:ignore-dirs`, `:ext`/`:exts`, `:max`, `:no-follow-dir-symlinks?`,
  `:no-fallback?`, `:timeout-ms`."
  ([dir] (list-files! dir {}))
  ([dir opts]
   (let [opts (or opts {})
         bin (resolve-bin opts)
         timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
     (if-not (available? opts)
       (if (:no-fallback? opts)
         {:ok? false :engine :blood :error :binary-missing :bin bin
          :err (str "binary not found: " bin)}
         (fallback-list-files! dir opts))
       (let [cmd (build-cmd bin dir opts)
             proc (apply p/process {:out :string :err :string} cmd)
             res (deref proc timeout-ms ::timeout)]
         (if (= ::timeout res)
           (do (p/destroy-tree proc)
               {:ok? false :engine :blood :error :timeout :bin bin :err "timed out"})
           (let [{:keys [exit out err]} res]
             (if (zero? (long (or exit 1)))
               (let [files (->> (str/split-lines (str out))
                                (remove str/blank?)
                                vec)]
                 {:ok? true :engine :blood :bin bin :files files :count (count files)})
               {:ok? false :engine :blood :bin bin :exit exit
                :err (str/trim (str (or (not-empty err) out)))}))))))))
