(ns bb-agent.blood-denial-classify
  "In-process Babashka FFI adapter over `libblood_denial_classify.dylib` (`babashka.ffi`).

  Classifies denial message text natively in one zero-heap pass, returning a
  packed u64 class code: 0 = no message match, 1..10 = regex class in
  `infer-denial-attribution` precedence order, bit 63 = abstain on non-ASCII
  byte for exact Java regex Unicode parity. Missing/unusable library, traps,
  and abstentions return `:bb-agent.blood-denial-classify/unavailable` so the
  caller falls back to the pure Clojure reference."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_DENIAL_CLASSIFY_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_denial_classify.dylib")

(def abstain-bit -9223372036854775808)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_DENIAL_CLASSIFY_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_denial_classify` shared library exists on disk."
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
               :classify (ffi/cfn lib "blood_denial_classify"
                                  [:pointer :uint64 :uint64]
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

(defn classify
  "Return the packed class code for `msg` and `flags` (bit 0 = file-tool?,
   bit 1 = shell-tool?), or `:bb-agent.blood-denial-classify/unavailable`
   when the native engine cannot answer: missing/unusable library, a runtime
   trap, an abstain-coded non-ASCII input, or an empty message."
  ([msg flags] (classify msg flags {}))
  ([msg flags opts]
   (if-let [bindings (try-bindings opts)]
     (if (str/blank? msg)
       0
       (try
         (let [^String s (str msg)
               ^bytes in-bytes (.getBytes s "UTF-8")
               in-len (alength in-bytes)]
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)]
               (ffi/write-array in-ptr :byte in-bytes)
               (let [c (long (invoke-native!
                               bindings
                               #((:classify bindings) in-ptr in-len (long (or flags 0)))))]
                 (if (or (neg? c) (not= 0 (bit-and c abstain-bit)))
                   ::unavailable
                   c)))))
         (catch Throwable _ ::unavailable)))
     ::unavailable)))
