(ns bb-agent.blood-session-scan
  "Babashka adapter over the native Blood `blood-session-scan` forensic kernel.
  Prefers in-process FFI (`libblood_session_scan.dylib`, `:transport :ffi`),
  falls back to CLI (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SESSION_SCAN_BIN")
(def lib-env-var "BLOOD_SESSION_SCAN_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_session_scan.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 4096)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-session-scan"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SESSION_SCAN_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-session-scan` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [f (java.io.File. ^String (str (resolve-bin opts)))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_session_scan` shared library exists on disk."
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
               :scan (ffi/cfn lib "blood_session_scan"
                              [:pointer :uint64 :uint32 :pointer :uint64]
                              :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (let [path (resolve-lib opts)]
    (when (and (non-blank path) (fs/regular-file? path))
      (try (load-ffi-bindings! path) (catch Throwable _ nil)))))

(defn- invoke-native! [{:keys [enter leave trap]} call-fn]
  (when-not (zero? (enter))
    (throw (ex-info "Unable to register thread with Blood runtime" {:error :thread-enter-failed})))
  (try
    (let [rc (call-fn) code (trap)]
      (when-not (zero? code)
        (throw (ex-info (str "Blood runtime trap " code) {:error :runtime-trap :trap code})))
      rc)
    (finally (leave))))

(defn- alloc-bytes [arena ^bytes bs]
  (let [n (alength bs) ptr (ffi/alloc arena (max 1 n))]
    (when (pos? n) (ffi/write-array ptr :byte bs))
    [ptr n]))

(defn- read-utf8 [ptr n]
  (if (pos? n) (String. ^bytes (ffi/read-array ptr :byte n) "UTF-8") ""))

(defn- ffi-scan! [bindings path {:keys [flat? capacity]}]
  (let [path-bs (.getBytes (str (or path "")) "UTF-8")
        flags (int (if flat? 1 0))
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[p-ptr p-len] (alloc-bytes arena path-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:scan bindings) p-ptr p-len flags out-ptr cap)))]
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
                (if-let [err-kind (:error parsed)]
                  {:ok? false :engine :blood :transport :ffi :lib lib-path
                   :error (if (= "not_found" err-kind) :not-found (keyword err-kind))
                   :err (or (:err parsed) (str err-kind))}
                  {:ok? true :engine :blood :transport :ffi :lib lib-path :data parsed}))
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(defn- count-occurrences [^String haystack ^String needle]
  (let [nlen (.length needle)]
    (if (zero? nlen)
      0
      (loop [pos 0 c 0]
        (let [idx (.indexOf haystack needle pos)]
          (if (neg? idx) c (recur (+ idx nlen) (inc c))))))))

(defn scan-text-fallback
  "Pure-Babashka fallback matching the native Blood scanner's marker set."
  [text]
  (let [s (str (or text ""))]
    {:bytes (long (count (.getBytes s "UTF-8")))
     :turns (count-occurrences s ":turn/started-at-ms")
     :halted_turns (count-occurrences s ":turn/ok false")
     :tool_results (count-occurrences s ":tool/name ")
     :errors (count-occurrences s ":status :error")
     :denied (count-occurrences s ":status :denied")
     :cce (count-occurrences s "cannot be cast to java.lang.CharSequence")
     :old_text_not_found (count-occurrences s "old_text not found")
     :syntax_refused (count-occurrences s "Refused: invalid ")
     :telegram_no_chat (count-occurrences s "this turn has no chat binding")
     :progress_halted (count-occurrences s ":turn/progress-halted? true")}))

(defn- hidden-under? [root f]
  (boolean (some #(str/starts-with? (str %) ".")
                 (fs/components (fs/relativize root f)))))

(defn- fallback-scan! [path {:keys [flat?]}]
  (let [p (str path)
        files (cond
                (and (fs/regular-file? p) (str/ends-with? p ".edn")) [p]
                (fs/directory? p) (->> (fs/glob p (if flat? "*.edn" "**.edn"))
                                       (remove #(hidden-under? p %))
                                       (filter fs/regular-file?)
                                       (map str)
                                       sort)
                :else nil)]
    (if (nil? files)
      {:ok? false :engine :babashka :error :not-found :err (str "cannot read " p)}
      (let [acc (reduce (fn [m f]
                          (if-let [row (try (scan-text-fallback (slurp f)) (catch Exception _ nil))]
                            (-> (merge-with + m row) (update :files inc))
                            m))
                        {:files 0 :bytes 0 :turns 0 :halted_turns 0 :tool_results 0
                         :errors 0 :denied 0 :cce 0 :old_text_not_found 0
                         :syntax_refused 0 :telegram_no_chat 0 :progress_halted 0}
                        files)]
        {:ok? true :engine :babashka :data acc}))))

(defn- cli-scan! [path {:keys [flat? timeout-ms no-fallback?] :as opts}]
  (let [bin (resolve-bin opts)
        timeout-ms (long (or timeout-ms default-timeout-ms))]
    (if-not (available? opts)
      (if no-fallback?
        {:ok? false :engine :blood :error :binary-missing :bin bin :err (str "binary not found: " bin)}
        (fallback-scan! path opts))
      (let [cmd (cond-> [bin "--json"] flat? (conj "--flat") true (conj (str path)))
            proc (apply p/process {:out :string :err :string} cmd)
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :engine :blood :transport :cli :error :timeout :bin bin :err "timed out"})
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (try
                {:ok? true :engine :blood :transport :cli :bin bin
                 :data (json/parse-string (str/trim (str out)) true)}
                (catch Exception e
                  {:ok? false :engine :blood :transport :cli :bin bin :error :parse-error
                   :err (ex-message e) :out out}))
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn scan!
  "Scan `path` (an `.edn` file or directory of `.edn` session logs).
  Uses in-process Blood FFI (`:transport :ffi`) when available and neither
  `:bin` nor `:no-ffi? true` is passed; falls back to CLI (`:transport :cli`),
  then pure Babashka (`:engine :babashka`)."
  ([path] (scan! path {}))
  ([path opts]
   (let [opts (or opts {})]
     (if-let [bindings (when (and (not (non-blank (:bin opts)))
                                  (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-scan! bindings path opts)
       (cli-scan! path opts)))))

(defn format-summary
  "Render a scan! receipt as one operator-friendly line."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-session-scan (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files bytes turns halted_turns progress_halted tool_results
                  errors denied cce old_text_not_found syntax_refused
                  telegram_no_chat]} (:data receipt)]
      (str "blood-session-scan [" (name (:engine receipt)) "]: "
           files " files (" bytes " B) | turns=" turns
           " halted=" halted_turns " progress_halted=" progress_halted
           " | tools=" tool_results " errors=" errors " denied=" denied
           " | cce=" cce " old_text=" old_text_not_found
           " syntax_refused=" syntax_refused " tg_no_chat=" telegram_no_chat))))
