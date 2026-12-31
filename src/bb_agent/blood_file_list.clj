(ns bb-agent.blood-file-list
  "Babashka adapter over the native Blood `blood-file-list` directory-walk
  kernel. Prefers in-process FFI (`libblood_file_list.dylib`, `:transport :ffi`),
  falls back to CLI (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_FILE_LIST_BIN")
(def lib-env-var "BLOOD_FILE_LIST_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_file_list.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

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

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_FILE_LIST_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env] (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-file-list` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [f (java.io.File. ^String (str (resolve-bin opts)))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_file_list` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path) (fs/regular-file? path))))))

(def ^:private lib-cache* (atom {}))

(defn- load-ffi-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :list (ffi/cfn lib "blood_file_list"
                              [:pointer :uint64 :pointer :uint64 :pointer :uint64
                               :uint64 :uint32 :pointer :uint64]
                              :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (when (ffi-available? opts)
    (let [path (resolve-lib opts)]
      (try (load-ffi-bindings! path) (catch Throwable _ nil)))))

(defn- invoke-native! [{:keys [enter leave trap]} call-fn]
  (when-not (zero? (enter))
    (throw (ex-info "Unable to register thread with Blood runtime"
                    {:error :thread-enter-failed})))
  (try
    (let [rc (call-fn)
          code (trap)]
      (when-not (zero? code)
        (throw (ex-info (str "Blood runtime trap " code)
                        {:error :runtime-trap :trap code})))
      rc)
    (finally (leave))))

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs)
        ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- normalize-exts [{:keys [ext exts]}]
  (->> (concat (when ext [ext]) exts)
       (map #(str/lower-case (str/trim (str (or % "")))))
       (remove str/blank?)
       (map #(if (str/starts-with? % ".") % (str "." %)))
       distinct vec))

(defn- matches-exts? [fname norm-exts]
  (or (empty? norm-exts)
      (let [low (str/lower-case fname)]
        (boolean (some #(str/ends-with? low %) norm-exts)))))

(defn- ignored-ancestor? [root-path p ignore-set]
  (when (seq ignore-set)
    (let [parts (str/split (str (fs/relativize root-path p)) #"[/\\]")]
      (boolean (some ignore-set (butlast parts))))))

(defn- ffi-list-files! [bindings dir {:keys [ignore-dirs max no-follow-dir-symlinks? capacity] :as opts}]
  (let [dir-bs (.getBytes (str (or dir "")) "UTF-8")
        ig-bs (.getBytes (str/join "," (sort (distinct (map str ignore-dirs)))) "UTF-8")
        ex-bs (.getBytes (str/join "," (normalize-exts opts)) "UTF-8")
        has-max? (some? max)
        max-n (long (if has-max? (clojure.core/max 0 max) 0))
        flags (int (bit-or (if no-follow-dir-symlinks? 1 0) (if has-max? 2 0)))
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (clojure.core/max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [i-ptr i-len] (alloc-bytes arena ig-bs)
                          [e-ptr e-len] (alloc-bytes arena ex-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:list bindings) d-ptr d-len i-ptr i-len e-ptr e-len
                                          max-n flags out-ptr cap)))]
                      (if (> needed cap)
                        {:overflow? true :needed needed}
                        {:overflow? false :raw (read-utf8 out-ptr needed)})))]
          (if (:overflow? res)
            (if (< attempts 2)
              (recur (:needed res) (inc attempts))
              {:ok? false :engine :blood :transport :ffi :lib lib-path
               :error :response-too-large :needed-bytes (:needed res)
               :err (str "Response too large: needed " (:needed res) " bytes")})
            (let [raw (:raw res)
                  files (if (str/blank? raw) []
                            (->> (str/split-lines raw) (remove str/blank?) vec))]
              {:ok? true :engine :blood :transport :ffi :lib lib-path
               :files files :count (count files)}))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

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
      (let [files (if (matches-exts? (str (fs/file-name root-path)) norm-exts) [root] [])
            files (if max-n (vec (take max-n files)) files)]
        {:ok? true :engine :babashka :files files :count (count files)})

      :else
      (let [files (->> (fs/glob root "**" {:hidden true
                                           :follow-links (not no-follow-dir-symlinks?)})
                       (filter fs/regular-file?)
                       (remove #(ignored-ancestor? root-path % ignore-set))
                       (filter #(matches-exts? (str (fs/file-name %)) norm-exts))
                       (map str) distinct sort
                       (#(if max-n (take max-n %) %)) vec)]
        {:ok? true :engine :babashka :files files :count (count files)}))))

(defn- build-cmd [bin dir {:keys [ignore-dirs max no-follow-dir-symlinks?] :as opts}]
  (let [norm-exts (normalize-exts opts)]
    (cond-> [bin]
      (seq ignore-dirs) (into (mapcat (fn [d] ["--ignore" (str d)])
                                      (sort (distinct (map str ignore-dirs)))))
      (seq norm-exts) (into (mapcat (fn [e] ["--ext" e]) norm-exts))
      max (into ["--max" (str (long (clojure.core/max 0 max)))])
      no-follow-dir-symlinks? (conj "--no-follow-dir-symlinks")
      true (conj (str dir)))))

(defn- cli-list-files! [dir opts]
  (let [bin (resolve-bin opts)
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
              {:ok? false :engine :blood :transport :cli :error :timeout
               :bin bin :err "timed out"})
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (let [files (->> (str/split-lines (str out)) (remove str/blank?) vec)]
                {:ok? true :engine :blood :transport :cli :bin bin
                 :files files :count (count files)})
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn list-files!
  "List regular files under `dir`, sorted and deduplicated.
  Prefers in-process Blood FFI (`:transport :ffi`) when available and neither
  `:bin` nor `:no-ffi? true` is passed; falls back to CLI (`:transport :cli`),
  then pure Babashka (`:engine :babashka`).
  Opts: `:bin`, `:lib`, `:no-ffi?`, `:capacity`, `:ignore-dirs`, `:ext`/`:exts`,
  `:max`, `:no-follow-dir-symlinks?`, `:no-fallback?`, `:timeout-ms`."
  ([dir] (list-files! dir {}))
  ([dir opts]
   (let [opts (or opts {})]
     (if-let [bindings (when (and (not (non-blank (:bin opts))) (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-list-files! bindings dir opts)
       (cli-list-files! dir opts)))))
