(ns bb-agent.blood-codegraph
  "Babashka adapter over the native Blood `blood-codegraph` static Clojure
  CodeGraph kernel. Prefers in-process FFI (`libblood_codegraph.dylib`,
  `:transport :ffi`), falls back to CLI (`:transport :cli`), then pure
  Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_CODEGRAPH_BIN")
(def lib-env-var "BLOOD_CODEGRAPH_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_codegraph.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-codegraph"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_CODEGRAPH_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env] (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-codegraph` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_codegraph` shared library exists on disk."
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
               :scan (ffi/cfn lib "blood_codegraph"
                              [:pointer :uint64 :pointer :uint64 :pointer :uint64]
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

(defn- ffi-scan! [bindings dir-vec callers-sym {:keys [capacity]}]
  (let [dirs-bs (.getBytes (str/join "," (map str dir-vec)) "UTF-8")
        sym-bs (.getBytes (str (or callers-sym "")) "UTF-8")
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dirs-bs)
                          [s-ptr s-len] (alloc-bytes arena sym-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:scan bindings) d-ptr d-len s-ptr s-len
                                          out-ptr cap)))]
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
              {:ok? true :engine :blood :transport :ffi :lib lib-path
               :data (json/parse-string (str/trim (:raw res)) true)}
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

;; The fallback counts files, lines, defs and tests and NEVER resolves require
;; edges, so :edges is nil, not 0: a 0 here reads as a measured zero while the
;; native kernel reports 1619 on the same tree (measured 2026-12-31).
(defn- fallback-scan! [dirs callers-sym]
  (let [files (->> dirs
                   (mapcat (fn [d]
                             (when (fs/directory? (str d))
                               (concat (fs/glob (str d) "**.clj")
                                       (fs/glob (str d) "**.cljc")
                                       (fs/glob (str d) "**.bb")))))
                   (map str)
                   (remove #(str/includes? % "/."))
                   distinct
                   sort
                   vec)]
    (if (empty? files)
      {:ok? true :engine :babashka
       :data (cond-> {:files 0 :lines 0 :defs 0 :tests 0 :edges nil}
               callers-sym (assoc :caller_hits 0 :callers []))}
      (let [res (reduce
                 (fn [acc f]
                   (let [txt (try (slurp f) (catch Exception _ ""))
                         ls (str/split-lines txt)
                         trimmed (map str/trim ls)
                         defs (count (filter #(or (str/starts-with? % "(defn ")
                                                  (str/starts-with? % "(defn- ")
                                                  (str/starts-with? % "(def ")
                                                  (str/starts-with? % "(defmacro ")
                                                  (str/starts-with? % "(defmulti ")) trimmed))
                         tests (count (filter #(or (str/starts-with? % "(deftest ")
                                                   (str/starts-with? % "(t/deftest ")) trimmed))
                         hit? (and callers-sym (str/includes? txt callers-sym))]
                     (cond-> (-> acc
                                 (update :files inc)
                                 (update :lines + (count ls))
                                 (update :defs + defs)
                                 (update :tests + tests))
                       hit? (update :callers conj f))))
                 {:files 0 :lines 0 :defs 0 :tests 0 :edges nil :callers []}
                 files)]
        {:ok? true :engine :babashka
         :data (if callers-sym
                 (assoc res :caller_hits (count (:callers res)))
                 (dissoc res :callers))}))))

(defn- cli-scan! [dir-vec callers-sym opts]
  (let [bin (resolve-bin opts)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
    (if-not (available? opts)
      (if (:no-fallback? opts)
        {:ok? false :engine :blood :error :binary-missing :bin bin
         :err (str "binary not found: " bin)}
        (fallback-scan! dir-vec callers-sym))
      (let [argv (cond-> [bin "--json"]
                   callers-sym (into ["--callers" callers-sym])
                   true (into (map str dir-vec)))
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
                  {:ok? false :engine :blood :transport :cli :bin bin
                   :error :parse-error :err (ex-message e) :out out}))
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn scan!
  "Scan one or more Clojure source directories via native Blood `blood-codegraph`.
  Prefers in-process FFI (`:transport :ffi`) when available and neither `:bin`
  nor `:no-ffi? true` is passed; falls back to CLI (`:transport :cli`), then
  pure Babashka (`:engine :babashka`, unless `:no-fallback? true`).
  Optional `:callers` string returns all files referencing that symbol."
  ([dirs] (scan! dirs {}))
  ([dirs opts]
   (let [opts (or opts {})
         dir-vec (vec (if (string? dirs) [dirs] dirs))
         callers-sym (non-blank (:callers opts))]
     (if-let [bindings (when (and (not (non-blank (:bin opts))) (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-scan! bindings dir-vec callers-sym opts)
       (cli-scan! dir-vec callers-sym opts)))))

(defn format-summary
  "Render a scan! receipt as one concise operator line, plus caller paths when
   `--callers` matched."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-codegraph (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files lines defs tests edges caller_hits callers]} (:data receipt)
          head (str "blood-codegraph [" (name (:engine receipt)) "]: "
                    files " files (" lines " LOC) | defs=" defs
                    " tests=" tests " edges=" (if (nil? edges) "unmeasured (fallback does not resolve require edges)" (str edges))
                    (when (some? caller_hits) (str " | caller_hits=" caller_hits)))]
      (if (seq callers)
        (str head "\n" (str/join "\n" (map #(str "  " %) callers)))
        head))))
