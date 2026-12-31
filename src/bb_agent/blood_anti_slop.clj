(ns bb-agent.blood-anti-slop
  "In-process Babashka FFI adapter over `libblood_anti_slop.dylib` (`babashka.ffi`).

  Runs all static anti-slop file detectors natively in Blood with exact parity
  to `bb-agent.anti-slop/detect-file-slop-clj`, returning normalized Clojure
  finding maps (keyword `:rule` and `:severity`) or `nil` when unavailable."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_ANTI_SLOP_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_anti_slop.dylib"))
(def default-ffi-capacity 16384)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_ANTI_SLOP_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_anti_slop` shared library exists on disk."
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
               :scan (ffi/cfn lib "blood_anti_slop_scan"
                              [:pointer :uint64 :pointer :uint64 :pointer :uint64]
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

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs)
        ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- normalize-finding [m]
  {:file (:file m)
   :line (long (:line m))
   :rule (keyword (:rule m))
   :severity (keyword (:severity m))
   :message (:message m)})

(defn- call-scan! [bindings ^bytes path-bytes ^bytes content-bytes init-cap]
  (loop [cap (max 2 (long init-cap)) attempts 0]
    (let [res (with-open [arena (ffi/confined-arena)]
                (let [[p-ptr p-len] (alloc-bytes arena path-bytes)
                      [c-ptr c-len] (alloc-bytes arena content-bytes)
                      out-ptr (ffi/alloc arena cap)
                      needed (long (invoke-native!
                                    bindings
                                    #((:scan bindings) p-ptr p-len c-ptr c-len out-ptr cap)))]
                  (if (> needed cap)
                    {:overflow? true :needed needed}
                    {:overflow? false :needed needed :raw (read-utf8 out-ptr needed)})))]
      (if (:overflow? res)
        (when (< attempts 2)
          (recur (:needed res) (inc attempts)))
        (let [^String raw (:raw res)]
          (if (= "[]" raw)
            []
            (mapv normalize-finding (json/parse-string raw true))))))))

(defn detect-file-slop
  "Run static anti-slop detectors against `path` + `content` via native
   `libblood_anti_slop.dylib`. Returns a vector of normalized finding maps,
   or `nil` when the native library is unavailable or fails."
  ([path content] (detect-file-slop path content {}))
  ([path content opts]
   (when-let [bindings (try-bindings opts)]
     (try
       (let [^bytes path-bytes (.getBytes (str path) "UTF-8")
             ^bytes content-bytes (.getBytes (str (or content "")) "UTF-8")
             init-cap (long (or (:capacity opts) default-ffi-capacity))]
         (call-scan! bindings path-bytes content-bytes init-cap))
       (catch Throwable _ nil)))))
