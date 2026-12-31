(ns bb-agent.blood-aci
  "In-process Babashka FFI adapter over `libblood_aci.dylib` (`babashka.ffi`).

  Accelerates `bb-agent.aci/strip-ansi` and fused `bb-agent.aci/clean-noise`
  natively over UTF-8 bytes with zero heap allocation on clean text, matching
  the pure-Clojure implementations byte-for-byte."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def default-lib "/Users/moe/.local/lib/libblood_aci.dylib")

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_ACI_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env "BLOOD_ACI_LIB"))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn available?
  "True when the resolved `libblood_aci` shared library exists on disk."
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
               :strip-ansi (ffi/cfn lib "blood_aci_strip_ansi"
                                    [:pointer :uint64 :pointer :uint64]
                                    :uint64)
               :clean-noise (ffi/cfn lib "blood_aci_clean_noise"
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

(defn- call-native [bindings fn-key ^bytes in-bytes cap]
  (let [in-len (alength in-bytes)
        native-fn (get bindings fn-key)]
    (with-open [arena (ffi/confined-arena)]
      (let [in-ptr (ffi/alloc arena in-len)
            out-ptr (ffi/alloc arena (max 1 cap))]
        (ffi/write-array in-ptr :byte in-bytes)
        (let [rc (long (invoke-native!
                        bindings
                        #(native-fn in-ptr in-len out-ptr cap)))]
          (if (zero? rc)
            {:changed? false}
            (let [out-len (dec rc)]
              (if (> out-len cap)
                {:overflow? true :needed out-len}
                {:changed? true
                 :text (if (pos? out-len)
                         (String. ^bytes (ffi/read-array out-ptr :byte out-len) "UTF-8")
                         "")}))))))))

(defn- run-transform [fn-key s opts]
  (when (some? s)
    (let [^String text (if (string? s) s (str s))]
      (if (zero? (.length text))
        text
        (when-let [bindings (try-bindings opts)]
          (let [^bytes in-bytes (.getBytes text "UTF-8")
                init-cap (+ (alength in-bytes) 256)
                res (call-native bindings fn-key in-bytes init-cap)]
            (cond
              (:overflow? res)
              (let [retry (call-native bindings fn-key in-bytes (:needed res))]
                (if (:changed? retry) (:text retry) text))
              (:changed? res) (:text res)
              :else text)))))))

(defn strip-ansi
  "Strip ANSI OSC/CSI escapes and C0/DEL control bytes via `libblood_aci.dylib`.
   Returns `s` (identical reference) when unchanged, the stripped string when
   modified, or `nil` if `s` is nil or the native library is unavailable."
  ([s] (strip-ansi s {}))
  ([s opts] (run-transform :strip-ansi s opts)))

(defn clean-noise
  "Run fused ANSI -> CR collapse -> base64 redact -> RLE cleanup via
   `libblood_aci.dylib`. Returns `s` (identical reference) when unchanged, the
   cleaned string when modified, or `nil` if `s` is nil or the native library is
   unavailable."
  ([s] (clean-noise s {}))
  ([s opts] (run-transform :clean-noise s opts)))
