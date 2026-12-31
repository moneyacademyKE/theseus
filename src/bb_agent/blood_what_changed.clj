(ns bb-agent.blood-what-changed
  "In-process Babashka FFI adapter over `libblood_what_changed.dylib` (`babashka.ffi`).

  Native arm64 Blood CHANGELOG outline extractor with exact byte-for-byte parity
  against `bb-agent.what-changed/outline-clj`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_WHAT_CHANGED_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_what_changed.dylib"))
(def default-ffi-capacity 16384)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_WHAT_CHANGED_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_what_changed` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (if (:no-ffi? opts)
     false
     (let [path (resolve-lib opts)]
       (boolean
        (and (non-blank path)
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
               :outline (ffi/cfn lib "blood_what_changed_outline"
                                 [:pointer :uint64 :pointer :uint64]
                                 :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (when-not (:no-ffi? opts)
    (let [path (resolve-lib opts)]
      (when (and (non-blank path)
                 (or (contains? @lib-cache* path)
                     (fs/regular-file? path)))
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

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs)
        ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- call-outline! [bindings ^bytes text-bytes init-cap]
  (loop [cap (max 16 (long init-cap)) attempts 0]
    (let [res (with-open [arena (ffi/confined-arena)]
                (let [[t-ptr t-len] (alloc-bytes arena text-bytes)
                      out-ptr (ffi/alloc arena cap)
                      needed (long (invoke-native!
                                    bindings
                                    #((:outline bindings) t-ptr t-len out-ptr cap)))]
                  (if (> needed cap)
                    {:overflow? true :needed needed}
                    {:overflow? false :raw (read-utf8 out-ptr needed)})))]
      (if (:overflow? res)
        (when (< attempts 2)
          (recur (:needed res) (inc attempts)))
        (mapv (fn [m] {:area (:area m) :points (vec (:points m))})
              (json/parse-string (:raw res) true))))))

(defn outline
  "Extract `[{:area \"...\" :points [\"...\"]} ...]` from a release map
   (`{:lines [...]}`) or raw release string via `libblood_what_changed.dylib`.
   Returns `nil` when unavailable or `:no-ffi?`."
  ([release] (outline release {}))
  ([release opts]
   (when-let [bindings (try-bindings opts)]
     (try
       (let [text (if (map? release)
                    (str/join "\n" (:lines release))
                    (str (or release "")))
             ^bytes text-bytes (.getBytes text "UTF-8")
             init-cap (long (or (:capacity opts) default-ffi-capacity))]
         (call-outline! bindings text-bytes init-cap))
       (catch Throwable _ nil)))))
