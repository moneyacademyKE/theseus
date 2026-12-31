(ns bb-agent.blood-security
  "In-process Babashka FFI adapter over `libblood_security.dylib` (`babashka.ffi`).

  Scans UTF-8 bytes natively in a single pass with zero heap allocation,
  returning a u64 signal bitmask matching `bb-agent.security/scan-injection`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def default-lib "/Users/moe/.local/lib/libblood_security.dylib")

(def ^:private signal-bits
  [[1 :zero-width-chars]
   [2 :html-comment]
   [4 :css-hidden]
   [8 :md-comment]
   [16 :instruction-override]
   [32 :system-impersonation]
   [64 :secrecy-directive]
   [128 :tool-coercion]])

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SECURITY_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env "BLOOD_SECURITY_LIB"))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn available?
  "True when the resolved `libblood_security` shared library exists on disk."
  ([] (available? {}))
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
               :scan (ffi/cfn lib "blood_security_scan"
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

(defn- decode-mask [^long mask]
  (if (zero? mask)
    []
    (reduce (fn [acc [bit kw]]
              (if (zero? (bit-and mask (long bit))) acc (conj acc kw)))
            []
            signal-bits)))

(defn scan-signals
  "Scan `text` for prompt-injection signals via native `libblood_security.dylib`.
   Returns a vector of matched signal keywords (empty vector when clean), or
   `nil` if the native library is unavailable."
  ([text] (scan-signals text {}))
  ([text opts]
   (let [^String s (str (or text ""))]
     (when-let [bindings (try-bindings opts)]
       (if (str/blank? s)
         []
         (let [^bytes in-bytes (.getBytes s "UTF-8")
               in-len (alength in-bytes)]
           (with-open [arena (ffi/confined-arena)]
             (let [in-ptr (ffi/alloc arena in-len)]
               (ffi/write-array in-ptr :byte in-bytes)
               (decode-mask
                (long (invoke-native!
                       bindings
                       #((:scan bindings) in-ptr in-len))))))))))))
