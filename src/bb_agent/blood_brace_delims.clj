(ns bb-agent.blood-brace-delims
  "In-process Babashka FFI adapter over `libblood_brace_delims.dylib` (`babashka.ffi`).

  Scans UTF-8 bytes natively in a single pass with zero heap allocation (up to
  4096 nesting depth) and zero output-buffer copy, unpacking a u64 result
  matching `bb-agent.tool.file-edit/delimiter-balance`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_BRACE_DELIMS_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_brace_delims.dylib")

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_BRACE_DELIMS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_brace_delims` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean
      (and (non-blank path)
           (or (contains? @lib-cache* path)
               (fs/regular-file? path)))))))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib
               :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :check (ffi/cfn lib "blood_brace_delims_check"
                               [:pointer :uint64]
                               :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path)
               (or (contains? @lib-cache* path)
                   (fs/regular-file? path)))
      (try (load-bindings! path) (catch Throwable _ nil)))))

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

(defn- unpack-result [^long packed]
  (if (zero? packed)
    {:ok? true}
    (let [kind-bit (bit-and (unsigned-bit-shift-right packed 62) 1)
          ch (char (bit-and (unsigned-bit-shift-right packed 48) 0xFF))
          line (bit-and packed 0xFFFFFFFFFFFF)]
      (if (zero? kind-bit)
        {:ok? false :unclosed ch :line line}
        {:ok? false :unexpected ch :line line}))))

(defn delimiter-balance
  "Check brace-language delimiter balance via native `libblood_brace_delims.dylib`.
   Returns {:ok? true}, {:ok? false :unclosed ch :line n},
   {:ok? false :unexpected ch :line n}, or `nil` when native library is unavailable."
  ([content] (delimiter-balance content {}))
  ([content opts]
   (when-let [bindings (try-bindings opts)]
     (let [^String s (str content)]
       (if (zero? (.length s))
         {:ok? true}
         (let [^bytes in-bytes (.getBytes s "UTF-8")
               in-len (alength in-bytes)]
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)]
               (ffi/write-array in-ptr :byte in-bytes)
               (unpack-result
                (long (invoke-native!
                       bindings
                       #((:check bindings) in-ptr in-len))))))))))))
