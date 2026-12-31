(ns bb-agent.blood-edit-match
  "In-process Babashka FFI adapter over `libblood_edit_match.dylib` (`babashka.ffi`).

  Single-pass native arm64 Blood engine implementing `fuzzy-line-matches` and
  `nearest-line-hint` with exact parity to `bb-agent.tool.file-edit`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_EDIT_MATCH_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_edit_match.dylib"))
(def default-ffi-capacity 4096)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_EDIT_MATCH_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_edit_match` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (if (:no-ffi? opts)
     false
     (let [path (resolve-lib opts)]
       (boolean
        (and (non-blank path)
             (or (contains? @lib-cache* path)
                 (fs/regular-file? path))))))))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib
               :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :match (ffi/cfn lib "blood_edit_fuzzy_match"
                               [:pointer :uint64 :pointer :uint64 :pointer :uint64]
                               :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (when-not (:no-ffi? opts)
    (let [path (resolve-lib opts)]
      (when (and (non-blank path)
                 (or (contains? @lib-cache* path)
                     (fs/regular-file? path)))
        (try (load-bindings! path) (catch Throwable _ nil))))))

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

(defn- call-match! [bindings ^bytes file-bytes ^bytes needle-bytes init-cap]
  (loop [cap (max 16 (long init-cap)) attempts 0]
    (let [res (with-open [arena (ffi/confined-arena)]
                (let [[f-ptr f-len] (alloc-bytes arena file-bytes)
                      [n-ptr n-len] (alloc-bytes arena needle-bytes)
                      out-ptr (ffi/alloc arena cap)
                      needed (long (invoke-native!
                                    bindings
                                    #((:match bindings) f-ptr f-len n-ptr n-len out-ptr cap)))]
                  (if (> needed cap)
                    {:overflow? true :needed needed}
                    {:overflow? false :raw (read-utf8 out-ptr needed)})))]
      (if (:overflow? res)
        (when (< attempts 2)
          (recur (:needed res) (inc attempts)))
        (let [parsed (json/parse-string (:raw res) true)]
          {:hits (mapv long (or (:hits parsed) []))
           :nearest-line (when-let [nl (:nearest_line parsed)] (long nl))})))))

(defn fuzzy-match
  "Run trimmed-line fuzzy matching and (when hits are empty) nearest-line hint
   scoring in one native pass via `libblood_edit_match.dylib`.
   Returns `{:hits [0-based-idx ...] :nearest-line 1-based-or-nil}`, or `nil`
   when unavailable or `:no-ffi?`."
  ([file-text needle-text] (fuzzy-match file-text needle-text {}))
  ([file-text needle-text opts]
   (when-let [bindings (try-bindings opts)]
     (try
       (let [^bytes file-bytes (.getBytes (str (or file-text "")) "UTF-8")
             ^bytes needle-bytes (.getBytes (str (or needle-text "")) "UTF-8")
             init-cap (long (or (:capacity opts) default-ffi-capacity))]
         (call-match! bindings file-bytes needle-bytes init-cap))
       (catch Throwable _ nil)))))
