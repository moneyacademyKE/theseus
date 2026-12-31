(ns bb-agent.blood-rsi-evidence
  "Babashka adapter over the native Blood `blood-rsi-evidence` windowed receipt
   scanner kernel.

   Prefers in-process FFI (`libblood_rsi_evidence.dylib`, `:transport :ffi`),
   falling back cleanly to the native CLI binary (`:transport :cli`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_RSI_EVIDENCE_BIN")
(def lib-env-var "BLOOD_RSI_EVIDENCE_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_rsi_evidence.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-rsi-evidence"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_RSI_EVIDENCE_BIN > default."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([] (resolve-info {} (System/getenv)))
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_RSI_EVIDENCE_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-rsi-evidence` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_rsi_evidence` shared library exists on disk."
  ([] (ffi-available? {}))
  ([opts]
   (let [path (resolve-lib opts)]
     (boolean (and (non-blank path) (fs/regular-file? path))))))

(def ^:private lib-cache* (atom {}))

(defn- load-ffi-bindings! [lib-path]
  (or (get @lib-cache* lib-path)
      (let [lib (ffi/load-library lib-path)
            b {:lib lib :path lib-path
               :enter (ffi/cfn lib "blood_thread_enter" [] :int32)
               :leave (ffi/cfn lib "blood_thread_leave" [] :void)
               :trap (ffi/cfn lib "blood_last_trap_code" [] :int32)
               :scan (ffi/cfn lib "blood_rsi_evidence"
                              [:pointer :uint64
                               :pointer :uint64
                               :pointer :uint64
                               :pointer :uint64]
                              :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path) (fs/regular-file? path))
      (try (load-ffi-bindings! path) (catch Throwable _ nil)))))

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
  (let [n (alength bs) ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- build-args [bin receipts-dir windows {:keys [exclude-prefixes]}]
  (-> [bin "--json"]
      (into (mapcat (fn [[start-ms end-ms]]
                      ["--window" (str (long start-ms) ":" (long end-ms))])
                    (or windows [])))
      (into (mapcat (fn [pfx]
                      (when (non-blank pfx)
                        ["--exclude-prefix" pfx]))
                    (or exclude-prefixes [])))
      (conj (str receipts-dir))))

(defn- normalize-cluster [c]
  (cond-> {:failure/key (:failure_key c)
           :tool (str (or (:tool c) "unknown"))
           :count (long (or (:count c) 0))
           :first-at (long (:first_at c))
           :last-at (long (:last_at c))}
    (some? (:failure_label c)) (assoc :failure/label (:failure_label c))))

(defn- normalize-window [w]
  (let [tools (into {}
                    (map (fn [t]
                           [(:tool t) {:calls (long (or (:calls t) 0))
                                       :incomplete-receipts (long (or (:incomplete_receipts t) 0))}]))
                    (or (:tools w) []))
        counts (into {}
                     (map (fn [c]
                            (let [nc (normalize-cluster c)]
                              [(:failure/key nc) nc])))
                     (or (:clusters w) []))
        owners (into (sorted-map)
                     (map (fn [o]
                            [(:failure_key o) (into (sorted-set) (or (:tools o) []))]))
                     (or (:signature_owners w) []))
        ledger (reduce (fn [acc {:keys [tool session ok count]}]
                         (assoc-in acc [tool [session ok]] (long (or count 0))))
                       {}
                       (or (:outcomes w) []))]
    {:start-ms (long (:start_ms w))
     :end-ms (long (:end_ms w))
     :total-receipts (long (or (:total_receipts w) 0))
     :signature-sample {:tools tools
                        :counts counts
                        :signature-owners owners}
     :ledger-outcomes ledger}))

(defn- normalize-report [raw]
  {:files-scanned (long (or (:files_scanned raw) 0))
   :total-lines (long (or (:total_lines raw) 0))
   :valid-rows (long (or (:valid_rows raw) 0))
   :excluded-rows (long (or (:excluded_rows raw) 0))
   :corrupt-lines (long (or (:corrupt_lines raw) 0))
   :undated-rows (long (or (:undated_rows raw) 0))
   :complete? (boolean (:complete raw))
   :windows (mapv normalize-window (or (:windows raw) []))})

(defn- ffi-scan! [bindings receipts-dir windows {:keys [exclude-prefixes capacity]}]
  (let [dir-bs (.getBytes (str (or receipts-dir "")) "UTF-8")
        win-csv (->> (or windows [])
                     (map (fn [[s e]] (str (long s) ":" (long e))))
                     (str/join ","))
        win-bs (.getBytes win-csv "UTF-8")
        excl-nl (->> (or exclude-prefixes [])
                     (filter non-blank)
                     (str/join "\n"))
        excl-bs (.getBytes excl-nl "UTF-8")
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [w-ptr w-len] (alloc-bytes arena win-bs)
                          [e-ptr e-len] (alloc-bytes arena excl-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:scan bindings)
                                          d-ptr d-len w-ptr w-len
                                          e-ptr e-len out-ptr cap)))]
                      (if (> needed cap)
                        {:overflow? true :needed needed}
                        {:overflow? false :raw (read-utf8 out-ptr needed)})))]
          (if (:overflow? res)
            (if (< attempts 2)
              (recur (:needed res) (inc attempts))
              {:ok? false :engine :blood :transport :ffi :lib lib-path
               :error :response-too-large :needed-bytes (:needed res)
               :err (str "Response too large: needed " (:needed res) " bytes")})
            (try
              (let [parsed (json/parse-string (str/trim (:raw res)) true)]
                (if (and (map? parsed) (:error parsed))
                  {:ok? false :engine :blood :transport :ffi :lib lib-path
                   :error (keyword (:error parsed))
                   :err (or (:err parsed) (str (:error parsed)))}
                  {:ok? true :engine :blood :transport :ffi :lib lib-path
                   :data (normalize-report parsed)}))
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(defn- cli-scan! [receipts-dir windows opts]
  (let [info (resolve-info opts)
        bin (:bin info)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
    (if-not (available? opts)
      (blood-bin/stamp
       {:ok? false :engine :blood :transport :cli :error :binary-missing
        :err (str "binary not found: " bin)}
       info)
      (let [cmd (build-args bin receipts-dir windows opts)
            proc (apply p/process {:out :string :err :string} cmd)
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              (blood-bin/stamp
               {:ok? false :engine :blood :transport :cli :error :timeout :err "timed out"}
               info))
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (try
                (let [parsed (json/parse-string (str/trim (str out)) true)]
                  (blood-bin/stamp
                   {:ok? true :engine :blood :transport :cli :data (normalize-report parsed)}
                   info))
                (catch Exception e
                  (blood-bin/stamp
                   {:ok? false :engine :blood :transport :cli :error :parse-error
                    :err (ex-message e) :out out}
                   info)))
              (blood-bin/stamp
               {:ok? false :engine :blood :transport :cli :error :exit-error :exit exit
                :err (str/trim (str (or (not-empty err) out)))}
               info))))))))

(defn scan-windows!
  "Run native `blood-rsi-evidence` over `receipts-dir` for `windows`
   (a sequence of `[start-ms end-ms]` epoch-millisecond pairs).
   Uses in-process Blood FFI (`:transport :ffi`) when available and neither
   `:bin` nor `:no-ffi? true` is passed; falls back cleanly to CLI (`:transport :cli`)."
  ([receipts-dir windows] (scan-windows! receipts-dir windows {}))
  ([receipts-dir windows opts]
   (let [opts (or opts {})]
     (if-let [bindings (when (and (not (non-blank (:bin opts)))
                                  (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-scan! bindings receipts-dir windows opts)
       (cli-scan! receipts-dir windows opts)))))
