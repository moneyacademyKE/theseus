(ns bb-agent.blood-clj-delims
  "Babashka adapter over the native Blood `blood-clj-delims` kernel for
   O(N) lexical Clojure delimiter diagnostics.

   Prefers in-process FFI (`libblood_clj_delims.dylib` via `babashka.ffi`)
   when available, falling back transparently to the CLI binary."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_CLJ_DELIMS_BIN")
(def lib-env-var "BLOOD_CLJ_DELIMS_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_clj_delims.dylib")
(def default-timeout-ms 15000)
(def ^:private default-ffi-capacity 1024)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-clj-delims"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_CLJ_DELIMS_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts))
       (non-blank (get env lib-env-var))
       default-lib)))

(defn available?
  "True when the resolved `blood-clj-delims` CLI binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_clj_delims` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path) (fs/regular-file? path))))))

(def ^:private lib-cache* (atom {}))

(defn- load-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib
               :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :diagnose (ffi/cfn lib "blood_clj_delims_diagnose"
                                  [:pointer :uint64 :pointer :uint64]
                                  :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path) (fs/regular-file? path))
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

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs)
        ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- str->char [s]
  (when (and (string? s) (pos? (count s)))
    (.charAt ^String s 0)))

(defn- one-fault
  "bd-de03: map ONE entry of the kernel `faults` array into the flat diag shape
   returned by `bb-agent.clj-delims/diagnose-delimiters-bb`."
  [f]
  (when (map? f)
    (let [kind (when (string? (:kind f)) (keyword (:kind f)))
          delim (str->char (:delim f))
          expected (str->char (:expected f))
          oa (:opened_at f)]
      (when (and kind (number? (:line f)) (number? (:col f)))
        (cond-> {:ok? false
                 :kind kind
                 :line (long (:line f))
                 :col (long (:col f))
                 :detail (str (:detail f))}
          delim (assoc :delim delim)
          expected (assoc :expected expected)
          (map? oa) (assoc :opened-at {:delim (str->char (:delim oa))
                                       :line (long (:line oa))
                                       :col (long (:col oa))}))))))

(defn- json->diag
  "Convert parsed JSON output from `blood-clj-delims` into the exact
   Clojure map shape returned by `bb-agent.clj-delims/diagnose-delimiters`.

   bd-de03: when the kernel names more than one imbalance its `faults` array
   becomes `:faults` (source order). The first fault is still spliced at
   :kind/:line/:col, so every existing caller on the flat fields is unaffected
   and a single-fault payload stays byte-identical to the pre-bd-de03 shape."
  [m]
  (when (map? m)
    (if (true? (:ok m))
      {:ok? true}
      (let [kind (when (string? (:kind m)) (keyword (:kind m)))
            delim (str->char (:delim m))
            expected (str->char (:expected m))
            oa (:opened_at m)
            opened-at (when (map? oa)
                        {:delim (str->char (:delim oa))
                         :line (long (:line oa))
                         :col (long (:col oa))})
            faults (into [] (remove nil?) (map one-fault (:faults m)))]
        (when (and kind (number? (:line m)) (number? (:col m)))
          (cond-> {:ok? false
                   :kind kind
                   :line (long (:line m))
                   :col (long (:col m))
                   :detail (str (:detail m))}
            delim (assoc :delim delim)
            expected (assoc :expected expected)
            opened-at (assoc :opened-at opened-at)
            (> (count faults) 1) (assoc :faults faults)))))))

(defn- diagnose-ffi [source opts]
  (when-let [bindings (try-bindings opts)]
    (try
      (let [in-bytes (.getBytes (str (or source "")) "UTF-8")
            init-cap (long (or (:capacity opts) default-ffi-capacity))]
        (loop [cap init-cap attempts 0]
          (let [res (with-open [arena (ffi/confined-arena)]
                      (let [[in-ptr in-len] (alloc-bytes arena in-bytes)
                            out-ptr (ffi/alloc arena (max 1 cap))
                            needed (long (invoke-native! bindings
                                                         #((:diagnose bindings) in-ptr in-len out-ptr cap)))]
                        (if (> needed cap)
                          {:overflow? true :needed needed}
                          {:raw (if (pos? needed)
                                  (String. ^bytes (ffi/read-array out-ptr :byte needed) "UTF-8")
                                  "")})))]
            (if (:overflow? res)
              (when (< attempts 2)
                (recur (:needed res) (inc attempts)))
              (json->diag (json/parse-string (str/trim (:raw res)) true))))))
      (catch Throwable _ nil))))

(defn- diagnose-cli [source opts]
  (let [bin (resolve-bin opts)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
    (when (available? opts)
      (try
        (let [proc (p/process {:in (str (or source ""))
                               :out :string
                               :err :string}
                              bin "--json" "-")
              res (deref proc timeout-ms ::timeout)]
          (if (= ::timeout res)
            (do (p/destroy-tree proc) nil)
            (let [{:keys [exit out]} res]
              (when (zero? (long (or exit 1)))
                (json->diag (json/parse-string (str/trim (str out)) true))))))
        (catch Exception _ nil)))))

(defn diagnose-delimiters
  "Run the native Blood `blood-clj-delims` scanner over Clojure `source`.
   Prefers in-process FFI via `libblood_clj_delims.dylib` when available
   (unless `:bin` is explicitly passed or `:no-ffi? true`), falling back
   cleanly to the CLI binary. Returns `nil` if unavailable or on error."
  ([source] (diagnose-delimiters source {}))
  ([source opts]
   (let [opts (or opts {})
         use-ffi? (and (not (:no-ffi? opts))
                       (not (contains? opts :bin))
                       (ffi-available? opts))]
     (or (when use-ffi? (diagnose-ffi source opts))
         (diagnose-cli source opts)))))
