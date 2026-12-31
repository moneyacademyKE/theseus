(ns bb-agent.blood-skill-parse
  "In-process Babashka FFI adapter over `libblood_skill_parse.dylib` (`babashka.ffi`).
  Zero-heap native `path-matches-glob?` (u64 1/0) and single-pass `parse-skill`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def lib-env-var "BLOOD_SKILL_PARSE_LIB")
(def default-lib
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/lib/libblood_skill_parse.dylib"))
(def default-ffi-capacity 16384)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SKILL_PARSE_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(def ^:private lib-cache* (atom {}))

(defn ffi-available?
  "True when the resolved `libblood_skill_parse` shared library exists on disk."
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
            b {:lib lib :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :glob-match (ffi/cfn lib "blood_skill_glob_match"
                                    [:pointer :uint64 :pointer :uint64] :uint64)
               :parse (ffi/cfn lib "blood_skill_parse"
                               [:pointer :uint64 :pointer :uint64] :uint64)}]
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
    (let [rc (call-fn) code (trap)]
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

(defn path-matches-glob?
  "Native zero-heap glob matcher via `libblood_skill_parse.dylib`.
   Returns `true`/`false`, or `nil` when native library is unavailable."
  ([path glob] (path-matches-glob? path glob {}))
  ([path glob opts]
   (when-let [bindings (try-bindings opts)]
     (try
       (let [^bytes p-bytes (.getBytes (str (or path "")) "UTF-8")
             ^bytes g-bytes (.getBytes (str glob) "UTF-8")]
         (with-open [arena (ffi/confined-arena)]
           (let [[p-ptr p-len] (alloc-bytes arena p-bytes)
                 [g-ptr g-len] (alloc-bytes arena g-bytes)]
             (= 1 (long (invoke-native!
                         bindings
                         #((:glob-match bindings) p-ptr p-len g-ptr g-len)))))))
       (catch Throwable _ nil)))))

(defn- call-parse-json! [bindings ^bytes raw-bytes init-cap]
  (loop [cap (max 16 (long init-cap)) attempts 0]
    (let [res (with-open [arena (ffi/confined-arena)]
                (let [[r-ptr r-len] (alloc-bytes arena raw-bytes)
                      out-ptr (ffi/alloc arena cap)
                      needed (long (invoke-native!
                                    bindings
                                    #((:parse bindings) r-ptr r-len out-ptr cap)))]
                  (if (> needed cap)
                    {:overflow? true :needed needed}
                    {:overflow? false :raw (read-utf8 out-ptr needed)})))]
      (if (:overflow? res)
        (when (< attempts 2) (recur (:needed res) (inc attempts)))
        (json/parse-string (:raw res) true)))))

(defn- decode-parsed [parsed]
  (if-not (:ok parsed)
    (let [data (cond-> {}
                 (:field parsed) (assoc :field (keyword (:field parsed)))
                 (contains? parsed :name) (assoc :name (:name parsed)))]
      (throw (ex-info (str (:error parsed)) data)))
    (let [globs (:globs parsed)
          bins (:requires_bins parsed)
          env (:requires_env parsed)
          trust (:trust parsed)]
      (cond-> {:name (:name parsed) :description (:description parsed) :body (:body parsed)}
        (seq globs) (assoc :globs (vec globs))
        (or (seq bins) (seq env)) (assoc :requires (cond-> {}
                                                     (seq bins) (assoc :bins (vec bins))
                                                     (seq env) (assoc :env (vec env))))
        (some? trust) (assoc :trust (keyword trust))))))

(defn parse-skill
  "Parse `SKILL.md` natively via `libblood_skill_parse.dylib`.
   Throws identical `ex-info` on invalid `SKILL.md`; returns `nil` when unavailable."
  ([raw] (parse-skill raw {}))
  ([raw opts]
   (when-let [bindings (try-bindings opts)]
     (when-let [parsed (try
                         (let [^bytes raw-bytes (.getBytes (str raw) "UTF-8")
                               init-cap (long (or (:capacity opts) default-ffi-capacity))]
                           (call-parse-json! bindings raw-bytes init-cap))
                         (catch Throwable _ nil))]
       (decode-parsed parsed)))))
