(ns bb-agent.blood-repo-symbols
  "In-process Babashka FFI adapter over `libblood_repo_symbols.dylib` (`babashka.ffi`).

  Fused single-pass native arm64 Blood extractor returning `{:ns :symbols :deps}`
  across Clojure, JS/TS, Rust, Go, Python, Shell, and Markdown with exact parity
  to `bb-agent.repo-map`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_REPO_SYMBOLS_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_repo_symbols.dylib"))
(def default-ffi-capacity 16384)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_REPO_SYMBOLS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_repo_symbols` shared library exists on disk."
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
               :extract (ffi/cfn lib "blood_repo_symbols_extract"
                                 [:pointer :uint64 :pointer :uint64 :pointer :uint64]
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

(defn- normalize-symbol [m]
  {:kind (keyword (:kind m))
   :name (:name m)
   :line (long (:line m))
   :public? (boolean (:public m))})

(defn- call-extract! [bindings ^bytes path-bytes ^bytes content-bytes init-cap]
  (loop [cap (max 16 (long init-cap)) attempts 0]
    (let [res (with-open [arena (ffi/confined-arena)]
                (let [[p-ptr p-len] (alloc-bytes arena path-bytes)
                      [c-ptr c-len] (alloc-bytes arena content-bytes)
                      out-ptr (ffi/alloc arena cap)
                      needed (long (invoke-native!
                                    bindings
                                    #((:extract bindings) p-ptr p-len c-ptr c-len out-ptr cap)))]
                  (if (> needed cap)
                    {:overflow? true :needed needed}
                    {:overflow? false :raw (read-utf8 out-ptr needed)})))]
      (if (:overflow? res)
        (when (< attempts 2)
          (recur (:needed res) (inc attempts)))
        (let [parsed (json/parse-string (:raw res) true)]
          {:ns (:ns parsed)
           :symbols (mapv normalize-symbol (or (:symbols parsed) []))
           :deps (when (some? (:deps parsed)) (vec (:deps parsed)))})))))

(defn extract
  "Extract `{:ns :symbols :deps}` from `path` + `content` in one native pass via
   `libblood_repo_symbols.dylib`. Returns `nil` when unavailable or `:no-ffi?`."
  ([path content] (extract path content {}))
  ([path content opts]
   (when-let [bindings (try-bindings opts)]
     (try
       (let [^bytes path-bytes (.getBytes (str path) "UTF-8")
             ^bytes content-bytes (.getBytes (str (or content "")) "UTF-8")
             init-cap (long (or (:capacity opts) default-ffi-capacity))]
         (call-extract! bindings path-bytes content-bytes init-cap))
       (catch Throwable _ nil)))))
