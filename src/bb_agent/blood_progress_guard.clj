(ns bb-agent.blood-progress-guard
  "In-process Babashka FFI adapter over `libblood_progress_guard.dylib` (`babashka.ffi`).

   Two kernels, one library:
   - `blood_pg_classify_mask(text: [u8]) -> u64` packs `bit-refusal` (1) and
     `bit-verify` (2); `abstain-bit` (1<<63) marks non-ASCII input.
   - `blood_pg_error_sig(msg: [u8], mut out: [u8]) -> u64` writes the message
     half of `bb-agent.progress-guard/error-signature-clj`, returning its byte
     length, `abstain-bit` on non-ASCII input, or `overflow-bit | needed` when
     `out` is too small (grow and retry).

   A missing or unusable library yields `:bb-agent.blood-progress-guard/unavailable`
   and non-ASCII input yields `:bb-agent.blood-progress-guard/abstain`, so callers
   fall back to the pure Clojure references rather than guessing."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_PROGRESS_GUARD_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_progress_guard.dylib")
(def unavailable :bb-agent.blood-progress-guard/unavailable)
(def abstain :bb-agent.blood-progress-guard/abstain)
(def bit-refusal 1)
(def bit-verify 2)
(def abstain-bit (bit-shift-left 1 63))
(def overflow-bit (bit-shift-left 1 62))
(def ^:private default-capacity 128)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_PROGRESS_GUARD_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_progress_guard` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path)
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
               :mask (ffi/cfn lib "blood_pg_classify_mask"
                              [:pointer :uint64] :uint64)
               :error-sig (ffi/cfn lib "blood_pg_error_sig"
                                   [:pointer :uint64 :pointer :uint64] :uint64)}]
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

(defn- mask-call [bindings ^bytes bs]
  (with-open [arena (ffi/confined-arena)]
    (let [n (alength bs)
          p (ffi/alloc arena (max n 1))]
      (ffi/write-array p :byte bs)
      (long (invoke-native! bindings #((:mask bindings) p n))))))

(defn classify-mask-native
  "Packed classification bitmask for `text`, or `abstain` / `unavailable`."
  ([text] (classify-mask-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^bytes bs (.getBytes (str (or text "")) "UTF-8")]
       (if (zero? (alength bs))
         0
         (try
           (let [rc (mask-call bindings bs)]
             (if (not (zero? (bit-and rc abstain-bit)))
               abstain
               rc))
           (catch Throwable _ unavailable))))
     unavailable)))

(defn refusal-message-native?
  "True when `text` carries a refusal marker; `abstain` / `unavailable` otherwise."
  ([text] (refusal-message-native? text {}))
  ([text opts]
   (let [m (classify-mask-native text opts)]
     (if (or (= m abstain) (= m unavailable))
       m
       (not (zero? (bit-and (long m) bit-refusal)))))))

(defn verify-shell-cmd-native?
  "True when `text` names a verification shell command; `abstain` / `unavailable` otherwise."
  ([text] (verify-shell-cmd-native? text {}))
  ([text opts]
   (let [m (classify-mask-native text opts)]
     (if (or (= m abstain) (= m unavailable))
       m
       (not (zero? (bit-and (long m) bit-verify)))))))

(defn- sig-call
  "One `blood_pg_error_sig` round trip with output capacity `cap`.
   Returns `[rc fit]`; `fit` is a String only on a clean, in-capacity result."
  [bindings ^bytes bs cap]
  (with-open [arena (ffi/confined-arena)]
    (let [n (alength bs)
          c (long (max cap 1))
          in (ffi/alloc arena (max n 1))
          out (ffi/alloc arena c)]
      (ffi/write-array in :byte bs)
      (let [rc (long (invoke-native! bindings
                                     #((:error-sig bindings) in n out c)))]
        [rc (when (and (not (neg? rc))
                       (zero? (bit-and rc abstain-bit))
                       (zero? (bit-and rc overflow-bit))
                       (<= rc c))
              (String. ^bytes (ffi/read-array out :byte (int rc)) "UTF-8"))]))))

(defn error-sig-native
  "Normalized error-signature message for `text` (without the `tool|` prefix),
   or `abstain` / `unavailable`. Starts at 128-byte capacity (normalized output
   is <=90 bytes) and grows-and-retries on `overflow-bit`; `:capacity` in
   `opts` allows forcing an overflow."
  ([text] (error-sig-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     (let [^bytes bs (.getBytes (str (or text "")) "UTF-8")]
       (if (zero? (alength bs))
         ""
         (try
           (let [cap (long (or (:capacity opts) default-capacity))
                 [rc fit] (sig-call bindings bs cap)]
             (cond
               (not (zero? (bit-and rc abstain-bit))) abstain
               (some? fit) fit
               (not (zero? (bit-and rc overflow-bit)))
               (let [needed (long (- rc overflow-bit))
                     [_ grow] (sig-call bindings bs needed)]
                 (if (string? grow) grow unavailable))
               :else unavailable))
           (catch Throwable _ unavailable))))
     unavailable)))
