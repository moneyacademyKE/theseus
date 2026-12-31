(ns bb-agent.blood-hashline
  "In-process Babashka FFI adapter over `libblood_hashline.dylib` (`babashka.ffi`).

  Accelerates `bb-agent.hashline/annotate-lines` natively in arm64 Blood using
  pure FIPS 180-4 SHA-256 with grow-and-retry buffer management, matching the
  pure-Clojure implementation byte-for-byte."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_HASHLINE_LIB")

(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_hashline.dylib"))

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_HASHLINE_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_hashline` shared library exists on disk."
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
               :annotate (ffi/cfn lib "blood_hashline_annotate"
                                  [:pointer :uint64 :uint64 :pointer :uint64]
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

(defn- call-native [bindings ^bytes in-bytes start-line cap]
  (let [in-len (alength in-bytes)
        annotate-fn (:annotate bindings)
        alloc-cap (max 1 (long cap))]
    (with-open [arena (ffi/confined-arena)]
      (let [in-ptr (ffi/alloc arena (max 1 in-len))
            out-ptr (ffi/alloc arena alloc-cap)]
        (when (pos? in-len) (ffi/write-array in-ptr :byte in-bytes))
        (let [needed (long (invoke-native!
                            bindings
                            #(annotate-fn in-ptr in-len (long start-line) out-ptr alloc-cap)))]
          (if (> needed alloc-cap)
            {:overflow? true :needed needed}
            {:text (if (pos? needed)
                     (String. ^bytes (ffi/read-array out-ptr :byte needed) "UTF-8")
                     "")}))))))

(defn annotate-lines
  "Format lines of `text` starting at 1-based `start-line` as `<n>:<hash>| <line>`
   via `libblood_hashline.dylib`. Returns `nil` when `:no-ffi?` is set or the
   native library is unavailable."
  ([text] (annotate-lines text 1 {}))
  ([text start-line] (annotate-lines text start-line {}))
  ([text start-line opts]
   (when-let [bindings (try-bindings opts)]
     (let [^String s (str (or text ""))]
       (if (zero? (.length s))
         ""
         (let [base (max 1 (long (or start-line 1)))
               ^bytes in-bytes (.getBytes s "UTF-8")
               init-cap (long (or (:capacity opts)
                                  (+ (alength in-bytes) (* 16 1024))))
               res (call-native bindings in-bytes base init-cap)]
           (if (:overflow? res)
             (:text (call-native bindings in-bytes base (:needed res)))
             (:text res))))))))
