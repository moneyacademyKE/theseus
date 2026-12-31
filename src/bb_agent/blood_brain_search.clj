(ns bb-agent.blood-brain-search
  "Babashka adapter over the native Blood `blood-brain-search` ranked full-text
  search kernel for Theseus brain/memory markdown corpora. Prefers in-process
  FFI (`libblood_brain_search.dylib`, `:transport :ffi`), falls back to CLI
  (`:transport :cli`), then pure Babashka (`:engine :babashka`)."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_BRAIN_SEARCH_BIN")
(def lib-env-var "BLOOD_BRAIN_SEARCH_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_brain_search.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 65536)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-brain-search"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_BRAIN_SEARCH_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-brain-search` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [bin (resolve-bin opts)
         f (java.io.File. ^String (str bin))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_brain_search` shared library exists on disk."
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
               :search (ffi/cfn lib "blood_brain_search"
                                [:pointer :uint64 :pointer :uint64 :uint64 :pointer :uint64]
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

(defn- ffi-search! [bindings dir query {:keys [limit capacity]}]
  (let [dir-bs (.getBytes (str (or dir "")) "UTF-8")
        q-bs (.getBytes (str (or query "")) "UTF-8")
        init-cap (long (or capacity default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[d-ptr d-len] (alloc-bytes arena dir-bs)
                          [q-ptr q-len] (alloc-bytes arena q-bs)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native!
                                        bindings
                                        #((:search bindings)
                                          d-ptr d-len q-ptr q-len limit out-ptr cap)))]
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

(defn- fallback-search! [dir query limit]
  (let [terms (->> (str/split (str/lower-case (str query)) #"\s+")
                   (map str/trim)
                   (remove str/blank?)
                   vec)]
    (cond
      (not (fs/directory? (str dir)))
      {:ok? false :engine :babashka :error :not-found :err (str "not a directory: " dir)}

      (empty? terms)
      {:ok? true :engine :babashka :data {:files_scanned 0 :total_hits 0 :hits []}}

      :else
      (let [files (->> (concat (fs/glob (str dir) "**.md") (fs/glob (str dir) "**.txt"))
                       (map str)
                       (remove #(str/includes? % "/."))
                       sort
                       vec)
            hits (->> files
                      (keep (fn [f]
                              (when-let [text (try (slurp f) (catch Exception _ nil))]
                                (let [low (str/lower-case text)
                                      plow (str/lower-case f)
                                      {:keys [matched score]}
                                      (reduce (fn [{:keys [matched score]} t]
                                                (let [bh (count-occurrences low t)
                                                      ph (count-occurrences plow t)]
                                                  (if (or (pos? bh) (pos? ph))
                                                    {:matched (inc matched)
                                                     :score (+ score (min 10 bh) (* 5 ph))}
                                                    {:matched matched :score score})))
                                              {:matched 0 :score 0}
                                              terms)]
                                  (when (pos? matched)
                                    (let [lines (str/split-lines text)
                                          [best-ln best-txt]
                                          (reduce (fn [[bl bt bh] [idx ln]]
                                                    (let [ll (str/lower-case ln)
                                                          h (count (filter #(str/includes? ll %) terms))]
                                                      (if (> h bh) [idx (str/trim ln) h] [bl bt bh])))
                                                  [1 "" 0]
                                                  (map-indexed (fn [i ln] [(inc i) ln]) lines))
                                          snip (if (> (count best-txt) 140) (subs best-txt 0 140) best-txt)]
                                      {:path f
                                       :score (+ score (* matched matched 3))
                                       :matched_terms matched
                                       :line best-ln
                                       :snippet snip}))))))
                      (sort-by (comp - :score))
                      vec)]
        {:ok? true :engine :babashka
         :data {:files_scanned (count files)
                :total_hits (count hits)
                :hits (vec (take limit hits))}}))))

(defn- cli-search! [dir query {:keys [limit timeout-ms no-fallback?] :as opts}]
  (let [bin (resolve-bin opts)]
    (if-not (available? opts)
      (if no-fallback?
        {:ok? false :engine :blood :error :binary-missing :bin bin
         :err (str "binary not found: " bin)}
        (fallback-search! dir query limit))
      (let [proc (p/process {:out :string :err :string}
                            bin "--json" "--limit" (str limit) (str dir) (str query))
            res (deref proc timeout-ms ::timeout)]
        (if (= ::timeout res)
          (do (p/destroy-tree proc)
              {:ok? false :engine :blood :transport :cli :error :timeout
               :bin bin :err "timed out"})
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

(defn search!
  "Search `dir` for `query` returning ranked hits `{:path :score :matched_terms :line :snippet}`.
  Uses in-process Blood FFI (`:transport :ffi`) when available and neither `:bin`
  nor `:no-ffi? true` is passed; falls back to CLI (`:transport :cli`), then
  pure Babashka (`:engine :babashka`) unless `:no-fallback? true`."
  ([dir query] (search! dir query {}))
  ([dir query opts]
   (let [opts (or opts {})
         norm-opts (assoc opts
                          :limit (long (max 1 (or (:limit opts) 10)))
                          :timeout-ms (long (or (:timeout-ms opts) default-timeout-ms)))]
     (if-let [bindings (when (and (not (non-blank (:bin opts))) (not (:no-ffi? opts)))
                         (try-ffi-bindings opts))]
       (ffi-search! bindings dir query norm-opts)
       (cli-search! dir query norm-opts)))))

(defn format-results
  "Render a search! receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-brain-search (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [files_scanned total_hits hits]} (:data receipt)
          hdr (str "blood-brain-search [" (name (:engine receipt)) "]: scanned "
                   files_scanned " files, " total_hits " hits (top " (count hits) ")")]
      (if (empty? hits)
        hdr
        (str hdr "\n"
             (str/join "\n"
                       (map (fn [{:keys [score path line snippet]}]
                              (str "  [" score "] " path ":" line " — " snippet))
                            hits)))))))
