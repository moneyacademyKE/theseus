(ns bb-agent.blood-narration-guard
  "In-process Babashka FFI adapter over `libblood_narration_guard.dylib` (`babashka.ffi`).

  Classifies turn narration natively in a single zero-heap pass per string,
  returning a packed u64 bitmask:
    bit 0 => imperative-edit-re    (prompt demands a concrete code/file change)
    bit 1 => text-deliverable-re   (prompt asks for prose/explanation instead)
    bit 2 => fake-done-claim-re    (reply claims mutations that never ran)

  The native engine is an ASCII byte scanner. When the input contains a non-ASCII
  byte (the Java patterns accept en/em dashes and rely on Unicode \\w/\\s), or the
  shared library is missing, unloadable, or traps, `mask` returns
  `:bb-agent.blood-narration-guard/unavailable` so the caller can fall back to the
  pure Clojure reference and keep exact regex parity. Traps degrade rather than
  escape: this guard runs on every assistant turn, so no failure mode may throw."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_NARRATION_GUARD_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_narration_guard.dylib")

(def bit-imperative-edit 1)

(def bit-text-deliverable 2)

(def bit-fake-done-claim 4)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_NARRATION_GUARD_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_narration_guard` shared library exists on disk."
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
               :mask (ffi/cfn lib "blood_narration_guard_mask"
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

(defn mask
  "Return the packed narration bitmask for `text` (see ns docstring), or
   `:bb-agent.blood-narration-guard/unavailable` when the native engine cannot
   answer: missing or unusable library, a runtime trap, or a non-ASCII input."
  ([text] (mask text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or text ""))]
       (if (zero? (.length s))
         0
         (try
           (let [^bytes in-bytes (.getBytes s "UTF-8")
                 in-len (alength in-bytes)]
             (with-open [arena (ffi/confined-arena)]
               (let [in-ptr (ffi/alloc arena in-len)]
                 (ffi/write-array in-ptr :byte in-bytes)
                 (let [m (long (invoke-native!
                                 bindings
                                 #((:mask bindings) in-ptr in-len)))]
                   (if (neg? m) ::unavailable m)))))
           (catch Throwable _ ::unavailable))))
     ::unavailable)))
