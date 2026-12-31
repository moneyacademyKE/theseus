(ns bb-agent.blood-session-search
  "Babashka adapter over the native Blood `blood-session-search` kernel.

   Prefers in-process FFI (`libblood_session_search.dylib`, `:transport :ffi`),
   falling back cleanly to the native CLI binary (`:transport :cli`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SESSION_SEARCH_BIN")
(def lib-env-var "BLOOD_SESSION_SEARCH_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_session_search.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 16384)
(def default-limit 10)
(def default-max-bytes 12582912)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-session-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_SESSION_SEARCH_BIN > default."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SESSION_SEARCH_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-session-search` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_session_search` shared library exists on disk."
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
               :search (ffi/cfn lib "blood_session_search"
                                [:pointer :uint64 :pointer :uint64
                                 :pointer :uint64 :pointer :uint64
                                 :uint64 :uint64 :uint32
                                 :pointer :uint64]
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
    (let [rc (call-fn) code (trap)]
      (when-not (zero? code)
        (throw (ex-info (str "Blood runtime trap " code)
                        {:error :runtime-trap :trap code})))
      rc)
    (finally (leave))))

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs) ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- ffi-search! [bindings sessions-dir query
                    {:keys [limit session prefix max-bytes sort capacity]}]
  (let [dir-bs (.getBytes (str (or sessions-dir "")) "UTF-8")
        q-bs (.getBytes (str (or query "")) "UTF-8")
        s-bs (.getBytes (or (non-blank session) "") "UTF-8")
        p-bs (.getBytes (or (non-blank prefix) "") "UTF-8")
        lim (long (if (some? limit) limit default-limit))
        max-b (long (if (some? max-bytes) max-bytes default-max-bytes))
        flags (int (if (= "mtime" (some-> sort name)) 1 0))
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [q-ptr q-len] (alloc-bytes arena q-bs)
                          [s-ptr s-len] (alloc-bytes arena s-bs)
                          [p-ptr p-len] (alloc-bytes arena p-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:search bindings)
                                          d-ptr d-len q-ptr q-len
                                          s-ptr s-len p-ptr p-len
                                          lim max-b flags out-ptr cap)))]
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
                (if (and (map? parsed) (:error parsed))
                  (let [err-kind (:error parsed)]
                    {:ok? false :engine :blood :transport :ffi :lib lib-path
                     :error (if (= "not_found" err-kind) :not-found (keyword err-kind))
                     :err (or (:err parsed) (str err-kind))})
                  {:ok? true :engine :blood :transport :ffi :lib lib-path
                   :hits (if (vector? parsed) parsed (vec parsed))}))
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(defn- build-args [bin sessions-dir query {:keys [limit session prefix max-bytes sort]}]
  (cond-> [bin "--json"]
    (some? limit) (conj "--limit" (str (long limit)))
    (non-blank session) (conj "--session" session)
    (non-blank prefix) (conj "--prefix" prefix)
    (some? max-bytes) (conj "--max-bytes" (str (long max-bytes)))
    (some? sort) (conj "--sort" (name sort))
    true (conj (str sessions-dir) (str query))))

(defn- cli-search! [sessions-dir query opts]
  (let [info (resolve-info opts)
        bin (:bin info)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
    (if-not (available? opts)
      (blood-bin/stamp
       {:ok? false :engine :blood :transport :cli :error :binary-missing
        :err (str "binary not found: " bin)}
       info)
      (let [cmd (build-args bin sessions-dir query opts)
            proc (apply p/process {:out :string :err :string} cmd)
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              (blood-bin/stamp
               {:ok? false :engine :blood :transport :cli :error :timeout
                :err "timed out"}
               info))
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (try
                (let [parsed (json/parse-string (str/trim (str out)) true)]
                  (blood-bin/stamp
                   {:ok? true :engine :blood :transport :cli
                    :hits (if (vector? parsed) parsed (vec parsed))}
                   info))
                (catch Exception e
                  (blood-bin/stamp
                   {:ok? false :engine :blood :transport :cli :error :parse-error
                    :err (ex-message e) :out out}
                   info)))
              (blood-bin/stamp
               {:ok? false :engine :blood :transport :cli :error :exit-error
                :exit exit :err (str/trim (str (or (not-empty err) out)))}
               info))))))))

(defn search!
  "Run native `blood-session-search` against `sessions-dir` for `query`.
   Uses in-process Blood FFI (`:transport :ffi`) when available and neither
   `:bin` nor `:no-ffi? true` is passed; falls back cleanly to CLI (`:transport :cli`)."
  ([sessions-dir query] (search! sessions-dir query {}))
  ([sessions-dir query opts]
   (let [opts (or opts {})]
     (if-let [bindings (when (and (not (non-blank (:bin opts)))
                                  (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-search! bindings sessions-dir query opts)
       (cli-search! sessions-dir query opts)))))
