(ns bb-agent.blood-archetypes
  "In-process Babashka FFI adapter over `libblood_archetypes.dylib` (`babashka.ffi`).

  Resolves the zero-LLM archetype router natively in one zero-heap pass per
  prompt, returning a packed u64 bitmask:
    bit 0  :security-auditor      bit 1  :scientific-debugger
    bit 2  :spec-auditor          bit 3  :hammock-architect
    bit 4  :dependency-steward    bit 5  :dataflow-optimizer
    bit 6  :repl-scientist        bit 7  explicit action/edit intent
    bit 8  >= 3 whitespace-delimited words after header stripping
    bit 63 abstain — caller must fall back to the Clojure reference

  The native engine is an ASCII byte scanner reproducing the Java regex
  semantics (`\\b` word boundaries, `(?m)^` line anchors, `(?s)` DOTALL bodies,
  ASCII case folding). When the input holds a byte >= 0x80 (the Clojure patterns
  accept em dashes and rely on Unicode), exceeds the 8192-byte scratch window,
  or the library is missing, unloadable, or traps, `mask-native` returns
  `:bb-agent.blood-archetypes/abstain` or `:bb-agent.blood-archetypes/unavailable`
  so the caller keeps exact regex parity via `bb-agent.archetypes/infer-archetype-clj`.
  This runs on every main turn, so no failure mode may throw: traps degrade."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_ARCHETYPES_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_archetypes.dylib")

(def bit-security 1)

(def bit-debug 2)

(def bit-spec 4)

(def bit-hammock 8)

(def bit-dep 16)

(def bit-dataflow 32)

(def bit-repl 64)

(def bit-action 128)

(def bit-words 256)

(def abstain-bit (bit-shift-left 1 63))

(def unavailable :bb-agent.blood-archetypes/unavailable)

(def abstain :bb-agent.blood-archetypes/abstain)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_ARCHETYPES_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_archetypes` shared library exists on disk."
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
               :mask (ffi/cfn lib "blood_archetypes_mask"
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
  "Return the packed archetype bitmask for `prompt` (see ns docstring) as a
   long, or `:bb-agent.blood-archetypes/abstain` when the native engine declines
   the input (any non-ASCII byte, or more than 8192 UTF-8 bytes), or
   `:bb-agent.blood-archetypes/unavailable` when it cannot answer at all
   (missing/unloadable library, thread-registration failure, runtime trap)."
  ([prompt] (mask-native prompt {}))
  ([prompt opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or prompt ""))]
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
                   (if (not (zero? (bit-and m abstain-bit)))
                     abstain
                     m)))))
           (catch Throwable _ unavailable))))
     unavailable)))
