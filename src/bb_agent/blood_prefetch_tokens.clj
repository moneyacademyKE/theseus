(ns bb-agent.blood-prefetch-tokens
  "In-process Babashka FFI adapter over `libblood_prefetch_tokens.dylib`.
  Fuses the five Turn-0 prompt token scans (path, dir, qualified symbol,
  namespace, marker) of `bb-agent.prefetch` into one native pass returning
  `{:paths [...] :dirs [...] :qsyms [...] :nss [...] :markers [...]}`.
  Abstains (yields `unavailable`) on any non-ASCII byte or unverifiable receipt,
  so the caller always falls back to the pure Babashka door."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_PREFETCH_TOKENS_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_prefetch_tokens.dylib"))
(def default-ffi-capacity 8192)
(def abstain-marker 4611686018427387904)
(def unavailable :bb-agent.blood-prefetch-tokens/unavailable)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_PREFETCH_TOKENS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved shared library is a regular file on disk."
  ([] (ffi-available? {}))
  ([opts]
   (if (:no-ffi? opts)
     false
     (let [path (resolve-lib opts)]
       (boolean (and (non-blank path)
                     (or (contains? @lib-cache* path)
                         (fs/regular-file? path))))))))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib
               :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :extract (ffi/cfn lib "blood_prefetch_tokens_extract"
                                 [:pointer :uint64 :pointer :uint64]
                                 :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (when-not (:no-ffi? opts)
    (let [path (resolve-lib opts)]
      (when (and (non-blank path)
                 (or (contains? @lib-cache* path) (fs/regular-file? path)))
        (try (load-bindings! path) (catch Throwable _ nil))))))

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

(defn- parse-tokens [^String raw]
  (let [m (json/parse-string raw true)]
    (when (map? m)
      {:paths (vec (map str (or (:paths m) [])))
       :dirs (vec (map str (or (:dirs m) [])))
       :qsyms (vec (map str (or (:qsyms m) [])))
       :nss (vec (map str (or (:nss m) [])))
       :markers (vec (map str (or (:markers m) [])))})))

(defn extract-prompt-tokens
  "One native pass over `prompt` returning the five distinct, order-preserving
   token vectors (markers capped at 4), or `unavailable` when the native door
   cannot prove an identical answer: absent library, runtime trap, exhausted
   capacity, non-ASCII abstention, or an unparseable receipt."
  ([prompt] (extract-prompt-tokens prompt {}))
  ([prompt opts]
   (if-not (ffi-available? opts)
     unavailable
     (if-let [bindings (try-bindings opts)]
       (let [^bytes bs (try (.getBytes (str prompt) "UTF-8")
                            (catch Throwable _ (.getBytes "" "UTF-8")))]
         (loop [cap (long (max 16 (or (:capacity opts) default-ffi-capacity)))
                attempts 0]
           (let [res (with-open [arena (ffi/confined-arena)]
                       (let [in-ptr (ffi/alloc arena (max 1 (alength bs)))
                             _ (when (pos? (alength bs))
                                 (ffi/write-array in-ptr :byte bs))
                             out-ptr (ffi/alloc arena (max 1 cap))
                             rc (long (invoke-native!
                                       bindings
                                       #((:extract bindings)
                                         in-ptr (alength bs) out-ptr cap)))
                             ]
                         (cond
                           (>= rc abstain-marker) {:verdict :abstain}
                           (> rc cap) (if (< attempts 2)
                                        {:verdict :grow :needed rc}
                                        {:verdict :capacity :needed rc})
                           :else {:verdict :ok
                                  :raw (String. ^bytes
                                                (ffi/read-array out-ptr :byte (int rc))
                                                "UTF-8")})))
                 ]
             (case (:verdict res)
               :grow (recur (:needed res) (inc attempts))
               :ok (or (try (parse-tokens (:raw res)) (catch Throwable _ nil))
                       unavailable)
               unavailable))))
       unavailable))))

(defn available?
  "True when a native token extraction of a probe prompt actually succeeds."
  ([] (available? {}))
  ([opts]
   (not (identical? unavailable (extract-prompt-tokens "src/a.clj TODO" opts)))))

(comment
  (ffi-available?)
  (resolve-lib {})
  (extract-prompt-tokens "src/a.clj bb-agent.foo/bar TODO" {}))
