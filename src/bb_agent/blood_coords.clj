(ns bb-agent.blood-coords
  "Babashka adapter over the native Blood `blood-coords` coordinate auditor
  kernel for Theseus brain/memory markdown corpora. Prefers in-process FFI
  (`libblood_coords.dylib`, `:transport :ffi`), falls back to CLI
  (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.java.io :as io]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_COORDS_BIN")
(def lib-env-var "BLOOD_COORDS_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_coords.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 8192)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-coords"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_COORDS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-coords` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_coords` shared library exists on disk."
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
               :coords (ffi/cfn lib "blood_coords"
                                [:pointer :uint64 :pointer :uint64 :pointer :uint64]
                                :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (non-blank path)
      (or (get @lib-cache* path)
          (when (fs/regular-file? path)
            (try (load-ffi-bindings! path) (catch Throwable _ nil)))))))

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

(defn- normalize-roots
  "Accept a single root or any collection of roots; always return a vector of
  strings so every caller downstream sees one shape."
  [repo-root]
  (cond
    (nil? repo-root) []
    (string? repo-root) [repo-root]
    (sequential? repo-root) (mapv str repo-root)
    :else [(str repo-root)]))

(defn- ffi-audit! [bindings brain-dir repo-root {:keys [capacity]}]
  (let [brain-bs (.getBytes (str (or brain-dir "")) "UTF-8")
        repo-bs (.getBytes (str/join "\n" (normalize-roots repo-root)) "UTF-8")
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[b-ptr b-len] (alloc-bytes arena brain-bs)
                          [r-ptr r-len] (alloc-bytes arena repo-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:coords bindings)
                                          b-ptr b-len r-ptr r-len out-ptr cap)))]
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

(def ^:private coord-re
  #"(?<![:/])([A-Za-z0-9_./-]+\.(?:clj|cljc|cljs|md|sh|bb|edn|json|txt|yml|yaml|blood|py|ts|tsx|js|jsx|rs|go|rb|java|toml|sql)):L?(\d+)(?:-L?(\d+))?")

(defn- extract-doc-refs [text]
  (loop [lines (str/split-lines (str text))
         line-no 1
         in-fence? false
         acc (transient [])]
    (if (empty? lines)
      (persistent! acc)
      (let [ln (first lines)
            trimmed (str/trim ln)]
        (if (or (str/starts-with? trimmed "```")
                (str/starts-with? trimmed "~~~"))
          (recur (rest lines) (inc line-no) (not in-fence?) acc)
          (let [acc' (if in-fence?
                       acc
                       (reduce (fn [a m]
                                 (let [target (nth m 1)
                                       l1 (parse-long (nth m 2))
                                       l2 (some-> (nth m 3) parse-long)]
                                   (if (str/starts-with? target "//")
                                     a
                                     (conj! a {:source_line line-no
                                               :target target
                                               :line l1
                                               :end_line (or l2 0)}))))
                               acc
                               (re-seq coord-re ln)))]
            (recur (rest lines) (inc line-no) in-fence? acc')))))))

(defn- walk-md [dir]
  (->> (file-seq (io/file (str dir)))
       (filter (fn [^java.io.File f]
                 (let [p (.getPath f)
                       n (.getName f)]
                   (and (.isFile f)
                        (str/ends-with? n ".md")
                        (not (str/includes? p "/."))
                        (not (str/includes? n ".bak"))))))
       (mapv #(.getPath ^java.io.File %))
       sort
       vec))

(defn- build-repo-index [roots]
  (let [files (->> (mapcat #(file-seq (io/file (str %))) roots)
                   (filter (fn [^java.io.File f]
                             (let [p (.getPath f)]
                               (and (.isFile f)
                                    (not (str/includes? p "/."))
                                    (not (str/includes? p "/node_modules/"))
                                    (not (str/includes? p "/target/"))
                                    (not (str/includes? p ".bak"))))))
                   (mapv #(.getPath ^java.io.File %))
                   sort)]
    (group-by #(str (fs/file-name (fs/path %))) files)))

(defn- resolve-target [target roots brain-dir by-base]
  (or (when (str/starts-with? target "/")
        (when (fs/regular-file? target) target))
      (some (fn [root]
              (let [direct (str (fs/path root target))]
                (when (fs/regular-file? direct) direct)))
            roots)
      (when (fs/regular-file? (str (fs/path brain-dir target)))
        (str (fs/path brain-dir target)))
      (let [base (str (fs/file-name (fs/path target)))
            cands (get by-base base)
            tail (str "/" target)]
        (or (first (filter #(str/ends-with? % tail) cands))
            (first cands)))))

(defn- count-lines [text]
  (let [n (count text)]
    (if (zero? n)
      0
      (let [newlines (count (filter #(= % \newline) text))]
        (if (= \newline (.charAt ^String text (dec n)))
          newlines
          (inc newlines))))))

(defn- fallback-audit! [brain-dir repo-root]
  (let [roots (normalize-roots repo-root)]
    (cond
      (not (fs/directory? (str brain-dir)))
      {:ok? false :engine :babashka :error :not-found
       :err (str "brain-dir not a directory: " brain-dir)}
      (not (every? #(fs/directory? (str %)) roots))
      {:ok? false :engine :babashka :error :not-found
       :err (str "repo-root not a directory: " repo-root)}
      :else
      (let [md-files (walk-md brain-dir)
            by-base (build-repo-index roots)
            line-cache (atom {})
            get-lines (fn [resolved]
                        (if (contains? @line-cache resolved)
                          (get @line-cache resolved)
                          (let [v (try (count-lines (slurp resolved))
                                       (catch Exception _ ::unreadable))]
                            (swap! line-cache assoc resolved v)
                            v)))
            add-unsup (fn [acc f source_line target line reason]
                        (update acc :unsupported conj
                                {:source f :source_line source_line
                                 :target target :line line :reason reason}))
            state (reduce
                   (fn [st f]
                     (if-let [text (try (slurp f) (catch Exception _ nil))]
                       (reduce
                        (fn [acc {:keys [source_line target line end_line]}]
                          (let [acc (update acc :refs_checked inc)
                                resolved (resolve-target target roots brain-dir by-base)]
                            (if-not resolved
                              (add-unsup acc f source_line target line "file_not_found")
                              (let [total-lines (get-lines resolved)
                                    check-line (max line end_line)]
                                (cond
                                  (= ::unreadable total-lines)
                                  (add-unsup acc f source_line target line "unreadable_file")
                                  (and (pos? line) (<= check-line total-lines))
                                  (update acc :ok_count inc)
                                  :else
                                  (add-unsup acc f source_line target line "line_out_of_bounds"))))))
                        st
                        (extract-doc-refs text))
                       st))
                   {:refs_checked 0 :ok_count 0 :unsupported []}
                   md-files)]
        {:ok? true :engine :babashka
         :data {:files_scanned (count md-files)
                :refs_checked (:refs_checked state)
                :ok_count (:ok_count state)
                :unsupported_count (count (:unsupported state))
                :unsupported (:unsupported state)}}))))

(defn- cli-audit! [brain-dir repo-root {:keys [timeout-ms no-fallback?] :as opts}]
  (let [bin (resolve-bin opts)]
    (if-not (available? opts)
      (if no-fallback?
        {:ok? false :engine :blood :error :binary-missing :bin bin
         :err (str "binary not found: " bin)}
        (fallback-audit! brain-dir repo-root))
      (let [argv (into [bin "--json" (str brain-dir)]
                       (mapcat (fn [r] ["--repo" (str r)]) (normalize-roots repo-root)))
            proc (apply p/process {:out :string :err :string} argv)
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

(defn audit!
  "Audit markdown coordinate citations under `brain-dir` against `repo-root`.
  Uses in-process Blood FFI (`:transport :ffi`) when available and neither `:bin`
  nor `:no-ffi? true` is passed; falls back to CLI (`:transport :cli`), then
  pure Babashka (`:engine :babashka`) unless `:no-fallback? true`."
  ([brain-dir repo-root] (audit! brain-dir repo-root {}))
  ([brain-dir repo-root opts]
   (let [opts (or opts {})
         norm-opts (assoc opts :timeout-ms (long (or (:timeout-ms opts) default-timeout-ms)))]
     (if-let [bindings (when (and (not (non-blank (:bin opts))) (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-audit! bindings brain-dir repo-root norm-opts)
       (cli-audit! brain-dir repo-root norm-opts)))))

(defn format-report
  "Render an `audit!` receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-coords (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files_scanned refs_checked ok_count unsupported_count unsupported]} (:data receipt)
          hdr (str "blood-coords [" (name (:engine receipt)) "]: scanned "
                   files_scanned " files, " refs_checked " refs checked, "
                   ok_count " ok, " unsupported_count " unsupported"
                   "\n  scope: every extracted ref is resolved; this adapter applies no "
                   "EXTERNAL / UNDECIDABLE / OUTSIDE-INDEX taxonomy, so ok_count is NOT "
                   "comparable to `bb coords` resolved and unsupported rows are NOT "
                   "DANGLING rows. Verdict: `bb coords`. Speed: `--fast`.")
          shown (take 25 unsupported)]
      (if (empty? shown)
        hdr
        (str hdr "\n"
             (str/join "\n"
                       (map (fn [{:keys [reason source source_line target line]}]
                              (str "  [" reason "] " source ":" source_line " -> " target ":" line))
                            shown))
             (when (> (count unsupported) (count shown))
               (str "\n  ... (+" (- (count unsupported) (count shown)) " more)")))))))
