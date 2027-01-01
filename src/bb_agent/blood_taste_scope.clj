(ns bb-agent.blood-taste-scope
  "In-process Babashka FFI adapter over `libblood_taste_scope.dylib` (`babashka.ffi`).

  Decides instruction scope natively in a single zero-heap pass, returning a
  packed u64 bitmask:
    bit 0 => one-off clause   (`bb-agent.taste-recall/one-off-clause?`)
    bit 1 => no-persist clause (`bb-agent.taste-recall/no-persist-clause?`)

  Parity with the Clojure reference is exact, including the negative lookahead
  on no-persist markers. When the shared library is missing or unusable the
  adapter returns `:bb-agent.blood-taste-scope/unavailable` so the caller can
  fall back to the pure Clojure implementation."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_TASTE_SCOPE_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_taste_scope.dylib")

(def bit-one-off 1)

(def bit-no-persist 2)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_TASTE_SCOPE_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_taste_scope` shared library exists on disk."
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
               :mask (ffi/cfn lib "blood_taste_scope_mask"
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

(defn mask-native
  "Return the packed scope bitmask for `text`, or
   `:bb-agent.blood-taste-scope/unavailable` when the native library is missing
   or unusable."
  ([text] (mask-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or text ""))]
       (if (zero? (.length s))
         0
         (let [^bytes in-bytes (.getBytes s "UTF-8")
               in-len (alength in-bytes)]
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)]
               (ffi/write-array in-ptr :byte in-bytes)
               (long (invoke-native!
                       bindings
                       #((:mask bindings) in-ptr in-len))))))))
     ::unavailable)))

(defn one-off-native?
  "True when the native engine classifies `text` as a one-off clause, or
   `:bb-agent.blood-taste-scope/unavailable` when the library is unusable."
  ([text] (one-off-native? text {}))
  ([text opts]
   (let [m (mask-native text opts)]
     (if (= ::unavailable m)
       ::unavailable
       (pos? (bit-and (long m) bit-one-off))))))

(defn no-persist-native?
  "True when the native engine classifies `text` as a no-persist clause, or
   `:bb-agent.blood-taste-scope/unavailable` when the library is unusable."
  ([text] (no-persist-native? text {}))
  ([text opts]
   (let [m (mask-native text opts)]
     (if (= ::unavailable m)
       ::unavailable
       (pos? (bit-and (long m) bit-no-persist))))))
