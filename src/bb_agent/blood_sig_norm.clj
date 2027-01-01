(ns bb-agent.blood-sig-norm
  "In-process Babashka FFI adapter over `libblood_sig_norm.dylib` (`babashka.ffi`).

  Two kernels, one library. `blood_claimed_actions_mask` classifies action claims
  in an agent reply in one zero-heap pass, packing a u64
  bitmask identical to `bb-agent.action-receipts/claimed-actions`: bit 0 => :send,
  bit 1 => :file. Fenced blocks stripped, sentences split after [.!?\\n] plus
  whitespace, negated sentences skipped wholesale. A missing or unusable library
  yields `:bb-agent.blood-sig-norm/unavailable` so callers fall back to Clojure."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_SIG_NORM_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_sig_norm.dylib")
(def bit-send 1)
(def bit-file 2)
(def unavailable ::unavailable)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SIG_NORM_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_sig_norm` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path)
                   (or (contains? @lib-cache* path) (fs/regular-file? path)))))))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            ;; wave-16 export; an older library without it still serves the mask,
            ;; so bind it leniently and let normalize-native report ::unavailable.
            norm (try (ffi/cfn lib "blood_sig_normalize"
                                [:pointer :uint64 :pointer :uint64] :uint64)
                      (catch Throwable _ nil))
            b {:lib lib :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :mask (ffi/cfn lib "blood_claimed_actions_mask" [:pointer :uint64] :uint64)
               :norm norm}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path)
               (or (contains? @lib-cache* path) (fs/regular-file? path)))
      (try (load-bindings! path) (catch Throwable _ nil)))))

(defn- invoke-native! [{:keys [enter leave trap]} call-fn]
  (when-not (zero? (enter))
    (throw (ex-info "Unable to register thread with Blood runtime" {:error :thread-enter-failed})))
  (try
    (let [rc (call-fn)
          code (trap)]
      (when-not (zero? code)
        (throw (ex-info (str "Blood runtime trap " code) {:error :runtime-trap :trap code})))
      rc)
    (finally (leave))))

(defn- norm-call
  "One `blood_sig_normalize` round trip with output capacity `cap`.
   Returns `[rc bytes]`; `bytes` is nil when the result did not fit (the
   grow-and-retry signal) or the kernel abstained on non-ASCII input."
  [bindings ^bytes bs cap]
  (with-open [arena (ffi/confined-arena)]
    (let [n (long (alength bs))
          c (long (max cap 1))
          in (ffi/alloc arena (max n 1))
          out (ffi/alloc arena c)
          f (:norm bindings)]
      (ffi/write-array in :byte bs)
      (let [rc (long (invoke-native! bindings #(f in n out c)))]
        [rc (when (and (not (neg? rc)) (<= rc c))
              (ffi/read-array out :byte (int rc)))]))))

(defn normalize-native
  "PII-free failure signature for `text`, or `::unavailable` when the library or
   its `blood_sig_normalize` symbol is missing, or when `text` holds a non-ASCII
   byte. Java `String/toLowerCase` is locale-sensitive and can change length on
   non-ASCII input, which this kernel deliberately does not reproduce; the
   Clojure reference owns that rare case. Byte-identical to
   `bb-agent.action-receipts/normalize-signature-text-clj` otherwise. The result
   can be LONGER than the input (`5` -> `<n>`), so a short buffer grows once."
  ([text] (normalize-native text {}))
  ([text opts]
   (let [bindings (try-bindings opts)]
     (if-not (:norm bindings)
       unavailable
       (let [^bytes bs (.getBytes (str (or text "")) "UTF-8")
             n (alength bs)]
         (if (zero? n)
           ""
           (let [[rc fit] (norm-call bindings bs n)]
             (cond
               (neg? rc) unavailable
               (some? fit) (String. ^bytes fit "UTF-8")
               :else
               (let [[_ grow] (norm-call bindings bs rc)]
                 (if (some? grow)
                   (String. ^bytes grow "UTF-8")
                   unavailable))))))))) )

(defn mask-native
  "Packed claim bitmask for `text`, or `::unavailable` when the library is missing or unusable."
  ([text] (mask-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or text ""))]
       (if (zero? (.length s))
         0
         (let [^bytes bs (.getBytes s "UTF-8")
               n (alength bs)]
           (with-open [arena (ffi/confined-arena)]
             (let [p (ffi/alloc arena n)]
               (ffi/write-array p :byte bs)
               (long (invoke-native! bindings #((:mask bindings) p n))))))))
     unavailable)))

(defn claimed-actions-native
  "Distinct claimed action kinds ([:send] / [:file] / both / []) in reply order, or
   `::unavailable`. Same contract as `bb-agent.action-receipts/claimed-actions`."
  ([reply] (claimed-actions-native reply {}))
  ([reply opts]
   (let [m (mask-native reply opts)]
     (if (= unavailable m)
       unavailable
       (cond-> []
         (pos? (bit-and (long m) bit-send)) (conj :send)
         (pos? (bit-and (long m) bit-file)) (conj :file))))))
