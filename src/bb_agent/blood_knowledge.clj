(ns bb-agent.blood-knowledge
  "Babashka adapter over the native Blood `blood-knowledge` guards kernel for
  Theseus brain/knowledge corpora. Prefers in-process FFI
  (`libblood_knowledge.dylib`, `:transport :ffi`), falls back to CLI
  (`:transport :cli`), with pure Babashka fallback in `bb-agent.knowledge`."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.time LocalDate]))

(def bin-env-var "BLOOD_KNOWLEDGE_BIN")
(def lib-env-var "BLOOD_KNOWLEDGE_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_knowledge.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-knowledge"))

(defn resolve-bin
  "Precedence: (:bin opts) > $BLOOD_KNOWLEDGE_BIN > ~/.local/bin/blood-knowledge."
  ([] (resolve-bin {} (System/getenv)))
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([] (resolve-info {} (System/getenv)))
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_KNOWLEDGE_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env] (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-knowledge` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_knowledge` shared library exists on disk."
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
               :guards (ffi/cfn lib "blood_knowledge_guards"
                                [:pointer :uint64 :pointer :uint64
                                 :pointer :uint64 :pointer :uint64]
                                :uint64)}]
        (swap! lib-cache* assoc lib-path b)
        b)))

(defn- try-ffi-bindings [opts]
  (when (ffi-available? opts)
    (let [path (resolve-lib opts)]
      (try (load-ffi-bindings! path) (catch Throwable _ nil)))))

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

(defn- normalize-row [r]
  {:slug (:slug r)
   :file (:file r)
   :status (keyword (or (:status r) "unmarked"))
   :fires (long (or (:fires r) 0))
   :verified (boolean (:verified r))
   :last-fired (:last_fired r)
   :machines (vec (or (:machines r) []))
   :ghosts (vec (or (:ghosts r) []))
   :guessed (vec (or (:guessed r) []))})

(defn- normalize-summary [raw]
  (let [n (long (or (:pages raw) 0))
        backed (long (or (:machine_backed raw) 0))
        idx (:index raw)]
    {:pages n
     :index {:dirs (vec (or (:dirs idx) []))
             :code-files (long (or (:code_files idx) 0))}
     :machine-backed backed
     :g (if (zero? n) 0.0 (double (/ backed n)))
     :wording-only (mapv normalize-row (:wording_only raw))
     :ghosted (mapv normalize-row (:ghosted raw))
     :guessed (mapv normalize-row (:guessed raw))}))

(defn- ffi-guards! [bindings dir index-dirs ledger-paths opts]
  (let [dir-bs (.getBytes (str (or dir "")) "UTF-8")
        idx-bs (.getBytes (str/join "\n" (map str (or index-dirs []))) "UTF-8")
        led-bs (.getBytes (str/join "\n" (map str (or ledger-paths []))) "UTF-8")
        init-cap (long (or (:capacity opts) default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [i-ptr i-len] (alloc-bytes arena idx-bs)
                          [l-ptr l-len] (alloc-bytes arena led-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:guards bindings) d-ptr d-len i-ptr i-len
                                          l-ptr l-len out-ptr cap)))]
                      (cond
                        (> needed cap) {:status :overflow :needed needed}
                        (zero? needed) {:status :missing}
                        :else {:status :ok :raw (read-utf8 out-ptr needed)})))]
          (case (:status res)
            :overflow
            (if (< attempts 2)
              (recur (:needed res) (inc attempts))
              {:ok? false :engine :blood :transport :ffi :lib lib-path
               :error :response-too-large :needed-bytes (:needed res)
               :err (str "Response too large: needed " (:needed res) " bytes")})

            :missing
            {:ok? false :engine :blood :transport :ffi :lib lib-path
             :error :no-such-path
             :err (str "knowledge guards: no such path — " dir)}

            :ok
            (let [parsed (json/parse-string (str/trim (:raw res)) true)]
              {:ok? true :engine :blood :transport :ffi :lib lib-path
               :data (normalize-summary parsed)}))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(defn- cli-guards! [dir index-dirs ledger-paths opts]
  (let [bin (resolve-bin opts)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))
        today (str (or (:today opts) (LocalDate/now)))
        max-age-days (long (or (:max-age-days opts) 30))]
    (if-not (available? opts)
      {:ok? false :engine :blood :transport :cli :error :binary-missing :bin bin
       :err (str "binary not found: " bin)}
      (let [argv (into [bin "guards" "--json" (str dir)
                        "--today" today
                        "--max-age-days" (str max-age-days)]
                       (concat
                        (mapcat (fn [d] ["--index" (str d)]) (or index-dirs []))
                        (mapcat (fn [l] ["--ledger" (str l)]) (or ledger-paths []))))
            proc (apply p/process {:out :string :err :string} argv)
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :engine :blood :transport :cli :error :timeout
               :bin bin :err "timed out"})
          (let [{:keys [exit out err]} res]
            (if (zero? (long (or exit 1)))
              (try
                (let [parsed (json/parse-string (str/trim (str out)) true)]
                  {:ok? true :engine :blood :transport :cli :bin bin
                   :data (normalize-summary parsed)})
                (catch Exception e
                  {:ok? false :engine :blood :transport :cli :bin bin
                   :error :parse-error :err (ex-message e) :out out}))
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn guards!
  "Run the native `blood-knowledge` guards kernel over `dir`, `index-dirs`,
  and optional `ledger-paths`. Prefers in-process FFI (`:transport :ffi`) when
  available and neither `:bin`, `:no-ffi? true`, `:today`, nor non-default
  `:max-age-days` is passed; falls back to CLI (`:transport :cli`)."
  ([dir index-dirs] (guards! dir index-dirs [] {}))
  ([dir index-dirs ledger-paths] (guards! dir index-dirs ledger-paths {}))
  ([dir index-dirs ledger-paths opts]
   (let [opts (or opts {})
         ffi-eligible? (and (not (non-blank (:bin opts)))
                            (not (:no-ffi? opts))
                            (nil? (:today opts))
                            (or (nil? (:max-age-days opts))
                                (= 30 (long (:max-age-days opts)))))]
     (if-let [bindings (when ffi-eligible? (try-ffi-bindings opts))]
       (ffi-guards! bindings dir index-dirs ledger-paths opts)
       (cli-guards! dir index-dirs ledger-paths opts)))))
