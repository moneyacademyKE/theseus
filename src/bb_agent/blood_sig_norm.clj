(ns bb-agent.blood-sig-norm
  "In-process Babashka FFI adapter over `libblood_sig_norm.dylib` (`babashka.ffi`).

  Classifies action claims in an agent reply in one zero-heap pass, packing a u64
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
            b {:lib lib :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :mask (ffi/cfn lib "blood_claimed_actions_mask" [:pointer :uint64] :uint64)}]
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
