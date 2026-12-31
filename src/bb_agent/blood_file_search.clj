(ns bb-agent.blood-file-search
  "Babashka adapter over the native Blood `blood-file-search` fast literal /
  case-insensitive workspace file search kernel. Prefers in-process FFI
  (`libblood_file_search.dylib`, `:transport :ffi`), falls back to CLI
  (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_FILE_SEARCH_BIN")
(def lib-env-var "BLOOD_FILE_SEARCH_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_file_search.dylib")
(def default-timeout-ms 15000)
(def default-max-bytes 1048576)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-file-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_FILE_SEARCH_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-file-search` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [f (java.io.File. ^String (str (resolve-bin opts)))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_file_search` shared library exists on disk."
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
               :search (ffi/cfn lib "blood_file_search"
                                [:pointer :uint64 :pointer :uint64 :uint32
                                 :uint64 :uint64 :pointer :uint64 :pointer :uint64]
                                :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path) (fs/regular-file? path))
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

(defn- ffi-search! [bindings dir pattern {:keys [limit max-bytes ignore-case? ext capacity]}]
  (let [dir-bs (.getBytes (str (or dir "")) "UTF-8")
        pat-bs (.getBytes (str (or pattern "")) "UTF-8")
        ext-bs (.getBytes (str (or ext "")) "UTF-8")
        flags (int (if ignore-case? 1 0))
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [p-ptr p-len] (alloc-bytes arena pat-bs)
                          [e-ptr e-len] (alloc-bytes arena ext-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:search bindings)
                                          d-ptr d-len p-ptr p-len flags
                                          limit max-bytes e-ptr e-len out-ptr cap)))]
                      (if (> needed cap)
                        {:overflow? true :needed needed}
                        {:overflow? false :raw (read-utf8 out-ptr needed)})))]
          (if (:overflow? res)
            (if (< attempts 2)
              (recur (:needed res) (inc attempts))
              {:ok? false :engine :blood :transport :ffi :lib lib-path
               :error :response-too-large :needed-bytes (:needed res)
               :err (str "Response too large: needed " (:needed res) " bytes")})
            (try
              (let [parsed (json/parse-string (str/trim (:raw res)) true)]
                (if-let [err-kind (:error parsed)]
                  {:ok? false :engine :blood :transport :ffi :lib lib-path
                   :error (if (= "not_found" err-kind) :not-found (keyword err-kind))
                   :err (or (:err parsed) (str err-kind))}
                  {:ok? true :engine :blood :transport :ffi :lib lib-path :data parsed}))
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(def ^:private skipped-dirs
  #{"node_modules" "target" "dist" "build" "venv" "__pycache__" "coverage"
    "vendor" "hourly-release" "code-snapshots" "releases" "locks"})

(def ^:private binary-exts
  #{".png" ".jpg" ".jpeg" ".gif" ".webp" ".ico" ".pdf" ".zip" ".tar" ".gz"
    ".bz2" ".xz" ".7z" ".jar" ".class" ".wasm" ".o" ".a" ".so" ".dylib"
    ".dll" ".exe" ".bin" ".db" ".sqlite" ".sqlite3" ".mp3" ".mp4" ".mov"
    ".wav" ".flac" ".ttf" ".otf" ".woff" ".woff2" ".pyc" ".beam" ".k2"})

(defn- skip-dir-name? [name]
  (or (str/starts-with? name ".") (contains? skipped-dirs name)))

(defn- binary-ext? [name]
  (let [low (str/lower-case name)]
    (boolean (some #(str/ends-with? low %) binary-exts))))

(defn- normalize-ext [ext]
  (let [s (str/lower-case (str/trim (str (or ext ""))))]
    (cond (str/blank? s) "" (str/starts-with? s ".") s :else (str "." s))))

(defn- has-null-byte? [^bytes bs]
  (let [lim (min 512 (alength bs))]
    (loop [i 0]
      (if (< i lim) (if (zero? (aget bs i)) true (recur (inc i))) false))))

(defn- clip-line [line]
  (if (<= (count line) 500) line (subs line 0 500)))

(defn- scan-file-into-state
  [{:keys [files-scanned total matches] :as acc} f {:keys [pat pat-low ci? limit max-bytes]}]
  (let [p (fs/path f)
        sz (try (fs/size p) (catch Exception _ Long/MAX_VALUE))]
    (if (> sz max-bytes)
      acc
      (let [bs (try (java.nio.file.Files/readAllBytes p) (catch Exception _ nil))]
        (if (or (nil? bs) (has-null-byte? bs))
          acc
          (let [text (String. ^bytes bs java.nio.charset.StandardCharsets/UTF_8)
                hit? (if ci? (str/includes? (str/lower-case text) pat-low)
                             (str/includes? text pat))]
            (if-not hit?
              (assoc acc :files-scanned (inc files-scanned))
              (let [[total' matches']
                    (reduce
                     (fn [[tot ms] [idx ln]]
                       (if (> tot limit)
                         (reduced [tot ms])
                         (let [col (if ci? (str/index-of (str/lower-case ln) pat-low)
                                           (str/index-of ln pat))]
                           (if (and col (not (neg? col)))
                             (let [tot' (inc tot)
                                   ms' (if (< (count ms) limit)
                                         (conj ms {:path f :line (inc idx)
                                                   :col (inc col) :text (clip-line ln)})
                                         ms)]
                               (if (> tot' limit) (reduced [tot' ms']) [tot' ms']))
                             [tot ms]))))
                     [total matches]
                     (map-indexed vector (str/split-lines text)))]
                {:files-scanned (inc files-scanned) :total total' :matches matches'}))))))))

(defn- walk-and-search-fallback [dir norm-ext q state]
  (if (> (:total state) (:limit q))
    state
    (let [entries (try (sort-by #(str (fs/file-name %)) (fs/list-dir dir))
                       (catch Exception _ nil))]
      (reduce
       (fn [acc entry]
         (if (> (:total acc) (:limit q))
           (reduced acc)
           (let [ename (str (fs/file-name entry))]
             (cond
               (fs/directory? entry {:nofollow-links true})
               (if (skip-dir-name? ename) acc (walk-and-search-fallback entry norm-ext q acc))
               (fs/regular-file? entry {:nofollow-links true})
               (if (and (not (str/starts-with? ename "."))
                        (not (binary-ext? ename))
                        (or (str/blank? norm-ext)
                            (str/ends-with? (str/lower-case ename) norm-ext)))
                 (scan-file-into-state acc (str entry) q)
                 acc)
               :else acc))))
       state
       entries))))

(defn- fallback-search! [dir pattern {:keys [limit ignore-case? ext max-bytes]}]
  (let [root (str dir) pat (str pattern) ci? (boolean ignore-case?)
        pat-low (when ci? (str/lower-case pat))
        norm-ext (normalize-ext ext)
        max-bytes (long (or max-bytes default-max-bytes))]
    (cond
      (not (fs/exists? root))
      {:ok? false :engine :babashka :error :not-found :err (str "path not found: " root)}
      (str/blank? pat)
      {:ok? true :engine :babashka
       :data {:files_scanned 0 :total_matches 0 :truncated false :matches []}}
      :else
      (let [q {:pat pat :pat-low pat-low :ci? ci? :limit limit :max-bytes max-bytes}
            state (walk-and-search-fallback (fs/path root) norm-ext q
                                            {:files-scanned 0 :total 0 :matches []})]
        {:ok? true :engine :babashka
         :data {:files_scanned (:files-scanned state) :total_matches (:total state)
                :truncated (> (:total state) (count (:matches state)))
                :matches (:matches state)}}))))

(defn- cli-search! [dir pattern {:keys [limit max-bytes ignore-case? ext timeout-ms no-fallback?] :as opts}]
  (let [bin (resolve-bin opts)]
    (if-not (available? opts)
      (if no-fallback?
        {:ok? false :engine :blood :error :binary-missing :bin bin
         :err (str "binary not found: " bin)}
        (fallback-search! dir pattern opts))
      (let [cmd (cond-> [bin "--json" "--limit" (str limit) "--max-bytes" (str max-bytes)]
                  ignore-case? (conj "--ignore-case")
                  ext (conj "--ext" ext)
                  true (conj (str dir) (str pattern)))
            proc (apply p/process {:out :string :err :string} cmd)
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :engine :blood :transport :cli :error :timeout
               :bin bin :err "timed out"})
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (try
                {:ok? true :engine :blood :transport :cli :bin bin
                 :data (json/parse-string (str/trim (str out)) true)}
                (catch Exception e
                  {:ok? false :engine :blood :transport :cli :bin bin :error :parse-error
                   :err (ex-message e) :out out}))
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn search!
  "Recursively search `dir` for literal `pattern`, returning matches
  `{:path :line :col :text}` plus `:files_scanned`, `:total_matches`, and
  `:truncated`. Uses in-process Blood FFI (`:transport :ffi`) when available
  and neither `:bin` nor `:no-ffi? true` is passed; falls back to CLI
  (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  ([dir pattern] (search! dir pattern {}))
  ([dir pattern opts]
   (let [opts (or opts {})
         norm-opts (assoc opts
                          :limit (long (max 1 (or (:limit opts) 50)))
                          :max-bytes (long (max 1 (or (:max-bytes opts) default-max-bytes)))
                          :ignore-case? (boolean (:ignore-case? opts))
                          :ext (non-blank (some-> (:ext opts) str/trim))
                          :timeout-ms (long (or (:timeout-ms opts) default-timeout-ms)))]
     (if-let [bindings (when (and (not (non-blank (:bin opts))) (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-search! bindings dir pattern norm-opts)
       (cli-search! dir pattern norm-opts)))))

(defn format-results
  "Render a search! receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-file-search (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files_scanned total_matches truncated matches]} (:data receipt)
          hdr (str "blood-file-search [" (name (:engine receipt)) "]: scanned "
                   files_scanned " files, " total_matches " matches"
                   (when truncated (str " (showing first " (count matches) ", truncated)"))
                   (when (and (not truncated) (pos? total_matches))
                     (str " (showing " (count matches) ")")))]
      (if (empty? matches)
        hdr
        (str hdr "\n"
             (str/join "\n" (map (fn [{:keys [path line col text]}]
                                   (str "  " path ":" line ":" col ": " text))
                                 matches)))))))
