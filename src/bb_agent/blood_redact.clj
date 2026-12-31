(ns bb-agent.blood-redact
  "In-process Babashka FFI adapter over `libblood_redact.dylib` (`babashka.ffi`).

  Scans UTF-8 bytes natively in a single pass with zero heap allocation on
  clean text, matching `bb-agent.redact/secret-patterns` byte-for-byte."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def default-lib "/Users/moe/.local/lib/libblood_redact.dylib")

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_REDACT_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env "BLOOD_REDACT_LIB"))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn available?
  "True when the resolved `libblood_redact` shared library exists on disk."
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
               :redact (ffi/cfn lib "blood_redact"
                                [:pointer :uint64 :pointer :uint64]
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

(defn- call-redact [bindings ^bytes in-bytes cap]
  (let [in-len (alength in-bytes)]
    (with-open [arena (ffi/confined-arena)]
      (let [in-ptr (ffi/alloc arena in-len)
            out-ptr (ffi/alloc arena (max 1 cap))]
        (ffi/write-array in-ptr :byte in-bytes)
        (let [rc (long (invoke-native!
                        bindings
                        #((:redact bindings) in-ptr in-len out-ptr cap)))]
          (cond
            (zero? rc) {:changed? false}
            :else
            (let [out-len (dec rc)]
              (if (> out-len cap)
                {:overflow? true :needed out-len}
                {:changed? true
                 :text (if (pos? out-len)
                         (String. ^bytes (ffi/read-array out-ptr :byte out-len) "UTF-8")
                         "")}))))))))

(defn redact-string
  "Scrub known secret shapes from `s` via native `libblood_redact.dylib`.
   Returns `s` (identical reference) when no redaction occurred, the redacted
   string when secrets were scrubbed, or `nil` if the native library is
   unavailable."
  ([s] (redact-string s {}))
  ([s opts]
   (when (some? s)
     (let [^String text (if (string? s) s (str s))]
       (if (zero? (.length text))
         text
         (when-let [bindings (try-bindings opts)]
           (let [^bytes in-bytes (.getBytes text "UTF-8")
                 init-cap (+ (alength in-bytes) 256)
                 res (call-redact bindings in-bytes init-cap)]
             (cond
               (:overflow? res)
               (let [retry (call-redact bindings in-bytes (:needed res))]
                 (if (:changed? retry) (:text retry) text))
               (:changed? res) (:text res)
               :else text))))))))
