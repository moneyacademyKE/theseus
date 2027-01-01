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

(def abstain-bit (bit-shift-left 1 63))

(def overflow-bit (bit-shift-left 1 62))

(def default-capacity 16384)

(def max-grow-attempts 8)

(def max-out-bytes 65536)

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
                              :uint64)
               ;; lenient: libraries built before the extractor shipped still load
               :extract (try (ffi/cfn lib "blood_taste_extract"
                                       [:pointer :uint64 :pointer :uint64]
                                       :uint64)
                             (catch Throwable _ nil))}]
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

(defn- decode-json
  "UTF-8 String of len bytes read from out-ptr."
  [out-ptr len]
  (when (pos? len)
    (String. (ffi/read-array out-ptr :byte (int len)) "UTF-8")))

(defn extract-native
  "Native port of bb-agent.taste/extract-taste-signals.

   Returns the JSON array of signal maps for text as a string, or
   :bb-agent.blood-taste-scope/abstain when the native engine declines a
   non-ASCII input, or :bb-agent.blood-taste-scope/unavailable when the library
   or the exported symbol is unusable. Opts :lib selects the library path and
   :capacity the initial output buffer size in bytes, default 16384; an
   undersized buffer grows to the length the library reports and retries up to
   max-grow-attempts times."
  ([text]
   (extract-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (if-not (:extract bindings)
       ::unavailable
       (let [s (str (or text ""))
             in-bytes (.getBytes s "UTF-8")
             in-len (alength in-bytes)
             cap0 (max 1 (long (or (:capacity opts) default-capacity)))]
         (if (zero? in-len)
           "[]"
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)
                   out-ptr (ffi/alloc arena max-out-bytes)
                   f (:extract bindings)]
               (ffi/write-array in-ptr :byte in-bytes)
               (loop [cap cap0 attempt 0]
                 (let [rc (long (invoke-native! bindings #(f in-ptr in-len out-ptr cap)))]
                   (cond
                     (not (zero? (bit-and rc abstain-bit)))
                     ::abstain

                     (not (zero? (bit-and rc overflow-bit)))
                     (let [need (long (bit-and rc (dec overflow-bit)))]
                       (if (or (>= attempt max-grow-attempts)
                               (zero? need)
                               (> need max-out-bytes))
                         ::unavailable
                         (recur (min (max need (inc cap)) max-out-bytes) (inc attempt))))

                     :else
                     (or (decode-json out-ptr rc) "[]")))))))))
     ::unavailable)))
