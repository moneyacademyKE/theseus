(ns bb-agent.blood-tool-hints
  "In-process Babashka FFI adapter over `libblood_tool_hints.dylib` (`babashka.ffi`).

  Classifies a tool error string natively in a single pass with zero heap
  allocation, unpacking a u64 kind code matching
  `bb-agent.tool-hints/classify-tool-failure`:
    0 nil, 1 :rate-limited, 2 :auth-expired, 3 :permission-denied,
    4 :timeout, 5 :not-found, 6 :syntax-error, 7 :stale-file,
    8 :unsupported-input."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_TOOL_HINTS_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_tool_hints.dylib")

(def ^:private kind-codes
  {1 :rate-limited
   2 :auth-expired
   3 :permission-denied
   4 :timeout
   5 :not-found
   6 :syntax-error
   7 :stale-file
   8 :unsupported-input})

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_TOOL_HINTS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_tool_hints` shared library exists on disk."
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
               :classify (ffi/cfn lib "blood_tool_hints_classify"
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

(defn classify-native
  "Classify a tool error string natively. Returns the failure kind keyword
   (:rate-limited, :auth-expired, :permission-denied, :timeout, :not-found,
   :syntax-error, :stale-file, :unsupported-input) or nil when generic.
   Returns `::unavailable` when the native library is missing or unusable, so
   the caller can fall back to the Clojure implementation."
  ([text] (classify-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or text ""))]
       (if (zero? (.length s))
         nil
         (let [^bytes in-bytes (.getBytes s "UTF-8")
               in-len (alength in-bytes)]
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)]
               (ffi/write-array in-ptr :byte in-bytes)
               (let [code (long (invoke-native!
                                bindings
                                #((:classify bindings) in-ptr in-len)))]
                 (get kind-codes code nil)))))))
     ::unavailable)))

