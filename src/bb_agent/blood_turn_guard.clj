(ns bb-agent.blood-turn-guard
  "In-process Babashka FFI adapter over `libblood_turn_guard.dylib` (`babashka.ffi`).

  Classifies a failure message into the same inert-rejection class keyword
  `bb-agent.doom-loop` produces — :syntax :script-shape :sandbox :codemode
  :edit-shape :argv :eval :inert — in one zero-heap pass over the bytes. A
  missing library, or any non-ASCII input (where `str/lower-case` folds Unicode
  and the ASCII-only scanner cannot promise parity), returns
  `:bb-agent.blood-turn-guard/unavailable` so the caller keeps the Clojure path."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_TURN_GUARD_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_turn_guard.dylib")
(def unavailable ::unavailable)

(def code->class
  "Packed u64 class code -> class keyword. Codes mirror the probe order in
   `bb-agent.doom-loop/inert-class`; code 63 is the scanner's own deferral
   signal for non-ASCII input and is absent here on purpose."
  {0 :syntax 1 :script-shape 2 :sandbox 3 :codemode 4 :edit-shape 5 :argv 6 :eval 7 :inert})

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_TURN_GUARD_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_turn_guard` shared library exists on disk."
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
               :code (ffi/cfn lib "blood_inert_class_code" [:pointer :uint64] :uint64)}]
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

(defn class-code-native
  "Packed inert-rejection class code for `text`, or `::unavailable` when the
   library is missing, unusable, or the scanner deferred (code 63)."
  ([text] (class-code-native text {}))
  ([text opts]
   (if-let [bindings (try-bindings opts)]
     ;; No empty-input shortcut: 0 is a live class code (:syntax), so returning it
     ;; for "" would mislabel the message. The scanner is asked with n=0 and
     ;; answers :inert, which is the reference's answer too.
     (let [^bytes bs (.getBytes (str (or text "")) "UTF-8")
           n (alength bs)
           m (with-open [arena (ffi/confined-arena)]
               (let [p (ffi/alloc arena (max 1 n))]
                 (when (pos? n) (ffi/write-array p :byte bs))
                 (long (invoke-native! bindings #((:code bindings) p n)))))]
       (get code->class (long m) unavailable))
     unavailable)))

(defn inert-class-native
  "Inert-rejection class keyword for `text` (:syntax … :inert), or `::unavailable`."
  ([text] (inert-class-native text {}))
  ([text opts] (class-code-native text opts)))
