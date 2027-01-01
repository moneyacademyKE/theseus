(ns bb-agent.blood-preflight
  "In-process Babashka FFI adapter over `libblood_preflight.dylib` (`babashka.ffi`).

  Resolves which of the 11 preflight rules in `bb-agent.preflight` fire over a
  whole file in ONE zero-heap native pass, returning a packed u64 bitmask:
    bit 0  anthropic-or-openai-key   bit 1  github-token-classic
    bit 2  github-token-fine         bit 3  slack-token
    bit 4  aws-access-key-id         bit 5  google-api-key
    bit 6  telegram-bot-token        bit 7  private-key-block
    bit 8  home-directory-path       bit 9  consumer-email
    bit 10 phone-number
    bit 63 abstain — caller must fall back to the Clojure reference

  The native engine is an ASCII byte scanner reproducing the Java regex
  semantics of `bb-agent.preflight` (word boundaries, negative lookbehind,
  case-sensitive literals). When the input holds a byte >= 0x80 (the Clojure
  patterns rely on Unicode `\\b`), or the library is missing, unloadable, or
  traps, `preflight-mask-native` returns
  `:bb-agent.blood-preflight/abstain` or `:bb-agent.blood-preflight/unavailable`
  so the caller keeps exact regex parity via the Clojure reference scan. This
  runs on every generated file that leaves the repo, so no failure mode may
  throw: traps degrade.

  Both sentinel keywords are written FULLY QUALIFIED on purpose — a `::alias/kw`
  reader shorthand does not survive being read from another namespace's file and
  would compare unequal to the fully qualified keyword at the call site."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_PREFLIGHT_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_preflight.dylib")

(def bit-sk 1)

(def bit-ghp 2)

(def bit-ghpat 4)

(def bit-xox 8)

(def bit-akia 16)

(def bit-aiza 32)

(def bit-tg 64)

(def bit-pem 128)

(def bit-home 256)

(def bit-email 512)

(def bit-phone 1024)

(def abstain-bit (bit-shift-left 1 63))

(def unavailable :bb-agent.blood-preflight/unavailable)

(def abstain :bb-agent.blood-preflight/abstain)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_PREFLIGHT_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_preflight` shared library exists on disk."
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
               :mask (ffi/cfn lib "blood_preflight_mask"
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

(defn preflight-mask-native
  "Return the packed rule bitmask for `s` (see ns docstring) as a long, or
   `:bb-agent.blood-preflight/abstain` when the native engine declines the
   input (any non-ASCII byte), or `:bb-agent.blood-preflight/unavailable` when
   it cannot answer at all (missing/unloadable library, thread-registration
   failure, runtime trap).

   Always test the abstain marker with `(not (zero? (bit-and m abstain-bit)))`
   — `pos?` is wrong because bit 63 makes the value negative."
  ([s] (preflight-mask-native s {}))
  ([s opts]
   (if-let [bindings (try-bindings opts)]
     (let [^String s (str (or s ""))]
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