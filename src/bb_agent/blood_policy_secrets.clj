(ns bb-agent.blood-policy-secrets
  "In-process Babashka FFI adapter over `libblood_policy_secrets.dylib` (`babashka.ffi`).

  Resolves which of the 10 secret detectors in `bb-agent.policy` match an
  outbound payload in one zero-heap pass, returning a packed u64 bitmask:
    bit 0  :openai-or-anthropic-key   bit 1  :github-token
    bit 2  :aws-access-key            bit 3  :stripe-secret
    bit 4  :slack-token               bit 5  :pem-private-key
    bit 6  :jwt-token                 bit 7  :google-api-key
    bit 8  :telegram-bot-token        bit 9  :database-url-credential
    bit 63 abstain — caller must fall back to the Clojure reference

  The native engine is an ASCII byte scanner reproducing the Java regex
  semantics of `bb-agent.policy/secret-detectors` (negative lookbehind /
  lookahead, ASCII case folding for the database-URL scheme). When the input
  holds a byte >= 0x80 (the Clojure patterns rely on Unicode `\\b`), or the
  library is missing, unloadable, or traps, `secret-mask-native` returns
  `:bb-agent.blood-policy-secrets/abstain` or
  `:bb-agent.blood-policy-secrets/unavailable` so the caller keeps exact regex
  parity via `bb-agent.policy/scan-secrets-clj`. This runs on every outbound
  payload, so no failure mode may throw: traps degrade."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_POLICY_SECRETS_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_policy_secrets.dylib")

(def bit-openai 1)

(def bit-github 2)

(def bit-aws 4)

(def bit-stripe 8)

(def bit-slack 16)

(def bit-pem 32)

(def bit-jwt 64)

(def bit-google 128)

(def bit-telegram 256)

(def bit-dburl 512)

(def abstain-bit (bit-shift-left 1 63))

(def unavailable :bb-agent.blood-policy-secrets/unavailable)

(def abstain :bb-agent.blood-policy-secrets/abstain)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_POLICY_SECRETS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_policy_secrets` shared library exists on disk."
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
               :mask (ffi/cfn lib "blood_policy_secret_mask"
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

(defn secret-mask-native
  "Return the packed detector bitmask for `s` (see ns docstring) as a long, or
   `:bb-agent.blood-policy-secrets/abstain` when the native engine declines the
   input (any non-ASCII byte), or
   `:bb-agent.blood-policy-secrets/unavailable` when it cannot answer at all
   (missing/unloadable library, thread-registration failure, runtime trap)."
  ([s] (secret-mask-native s {}))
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
