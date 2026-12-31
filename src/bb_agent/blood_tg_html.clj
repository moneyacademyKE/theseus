(ns bb-agent.blood-tg-html
  "In-process Babashka FFI adapter over `libblood_tg_html.dylib` (`babashka.ffi`).

  Accelerates `bb-agent.telegram-rich/to-html` natively over UTF-8 bytes with
  grow-and-retry buffer management, matching the pure-Clojure implementation
  byte-for-byte."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_TG_HTML_LIB")

(def default-lib "/Users/moe/.local/lib/libblood_tg_html.dylib")

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_TG_HTML_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_tg_html` shared library exists on disk."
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
               :render (ffi/cfn lib "blood_tg_html_render"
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

(defn- call-native [bindings ^bytes in-bytes cap]
  (let [in-len (alength in-bytes)
        render-fn (:render bindings)
        alloc-cap (max 1 (long cap))]
    (with-open [arena (ffi/confined-arena)]
      (let [in-ptr (ffi/alloc arena in-len)
            out-ptr (ffi/alloc arena alloc-cap)]
        (ffi/write-array in-ptr :byte in-bytes)
        (let [needed (long (invoke-native!
                            bindings
                            #(render-fn in-ptr in-len out-ptr alloc-cap)))]
          (if (> needed alloc-cap)
            {:overflow? true :needed needed}
            {:text (if (pos? needed)
                     (String. ^bytes (ffi/read-array out-ptr :byte needed) "UTF-8")
                     "")}))))))

(defn to-html
  "Render lightweight Markdown to Telegram HTML via `libblood_tg_html.dylib`.
   Returns `nil` if `s` is nil, `:no-ffi?` is set, or the native library is
   unavailable. Supports `:capacity` in `opts` to set the initial output buffer
   size (grow-and-retry automatically reallocates on overflow)."
  ([s] (to-html s {}))
  ([s opts]
   (when (some? s)
     (let [^String text (if (string? s) s (str s))]
       (when-let [bindings (try-bindings opts)]
         (if (zero? (.length text))
           ""
           (let [^bytes in-bytes (.getBytes text "UTF-8")
                 init-cap (long (or (:capacity opts)
                                    (+ (alength in-bytes) (quot (alength in-bytes) 2) 256)))
                 res (call-native bindings in-bytes init-cap)]
             (if (:overflow? res)
               (:text (call-native bindings in-bytes (:needed res)))
               (:text res)))))))))
