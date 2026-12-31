(ns bb-agent.blood-shell-lexer
  "Babashka adapter over the native Blood `blood-shell-lexer` kernel.
  Prefers in-process FFI (`libblood_shell_lexer.dylib`, `:transport :ffi`),
  falls back to the CLI binary (`:transport :cli`) when `:bin` is explicitly
  overridden or the dylib is absent, and to pure Babashka (`:engine :babashka`)
  backed by `bb-agent.shell-lexer` when both are absent."
  (:require [babashka.ffi :as ffi]
            [babashka.fs :as fs]
            [babashka.process :as p]
            [bb-agent.blood-bin :as blood-bin]
            [bb-agent.shell-lexer :as shell-lexer]
            [cheshire.core :as json]
            [clojure.string :as str]))

(def bin-env-var "BLOOD_SHELL_LEXER_BIN")
(def lib-env-var "BLOOD_SHELL_LEXER_LIB")
(def default-lib "/Users/moe/.local/lib/libblood_shell_lexer.dylib")
(def default-timeout-ms 15000)
(def default-ffi-capacity 16384)

(defn- non-blank [x]
  (when (and (string? x) (not (str/blank? x))) x))

(defn default-bin []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/blood-shell-lexer"))

(defn resolve-bin
  "Precedence: (:bin opts) > this adapter's env var > default, unchanged."
  ([opts] (resolve-bin opts (System/getenv)))
  ([opts env] (blood-bin/resolve-bin opts env bin-env-var default-bin)))

(defn resolve-info
  "`resolve-bin` plus provenance: {:bin :source :env-var :overridden?}."
  ([opts] (resolve-info opts (System/getenv)))
  ([opts env] (blood-bin/resolve opts env bin-env-var default-bin)))

(defn resolve-lib
  "Precedence: (:lib opts) > $BLOOD_SHELL_LEXER_LIB > default-lib."
  ([] (resolve-lib {} (System/getenv)))
  ([opts] (resolve-lib opts (System/getenv)))
  ([opts env]
   (or (non-blank (:lib opts)) (non-blank (get env lib-env-var)) default-lib)))

(defn available?
  "True when the resolved `blood-shell-lexer` binary is an executable file."
  ([] (available? {}))
  ([opts]
   (let [f (java.io.File. ^String (str (resolve-bin opts)))]
     (and (.exists f) (.isFile f) (.canExecute f)))))

(defn ffi-available?
  "True when the resolved `libblood_shell_lexer` shared library exists on disk."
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
               :lex (ffi/cfn lib "blood_shell_lex"
                             [:pointer :uint64 :pointer :uint64] :uint64)}]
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

(defn- ffi-lex! [bindings cmd opts]
  (let [in-bytes (.getBytes (str (or cmd "")) "UTF-8")
        init-cap (long (or (:capacity opts) default-ffi-capacity))
        lib-path (:path bindings)]
    (try
      (loop [cap (max 1 init-cap) attempts 0]
        (let [res (with-open [arena (ffi/confined-arena)]
                    (let [[in-ptr in-len] (alloc-bytes arena in-bytes)
                          out-ptr (ffi/alloc arena cap)
                          needed (long (invoke-native! bindings
                                                       #((:lex bindings) in-ptr in-len out-ptr cap)))]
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
              {:ok? true :engine :blood :transport :ffi :lib lib-path
               :data (json/parse-string (str/trim (:raw res)) true)}
              (catch Exception e
                {:ok? false :engine :blood :transport :ffi :lib lib-path
                 :error :parse-error :err (ex-message e) :out (:raw res)})))))
      (catch Throwable t
        {:ok? false :engine :blood :transport :ffi :lib lib-path
         :error (or (:error (ex-data t)) :ffi-error) :err (ex-message t)}))))

(defn- scan-surface-flags [s]
  (let [n (count s)]
    (loop [i 0 mode :normal has-redir false has-sub false has-bg false bt false]
      (if (>= i n)
        {:has-redirect has-redir :has-subshell has-sub
         :has-background has-bg :unterminated-backtick bt}
        (let [ch (.charAt ^String s i)
              nxt (when (< (inc i) n) (.charAt ^String s (inc i)))]
          (case mode
            :single
            (recur (inc i) (if (= ch \') :normal :single) has-redir has-sub has-bg bt)
            :double
            (cond
              (= ch \\) (recur (+ i 2) :double has-redir has-sub has-bg bt)
              (= ch \") (recur (inc i) :normal has-redir has-sub has-bg bt)
              (and (= ch \$) (= nxt \()) (recur (+ i 2) :double has-redir true has-bg bt)
              (= ch \`) (recur (inc i) :double has-redir true has-bg (not bt))
              :else (recur (inc i) :double has-redir has-sub has-bg bt))
            :normal
            (cond
              (= ch \\) (recur (+ i 2) :normal has-redir has-sub has-bg bt)
              (= ch \') (recur (inc i) :single has-redir has-sub has-bg bt)
              (= ch \") (recur (inc i) :double has-redir has-sub has-bg bt)
              (and (= ch \$) (= nxt \()) (recur (+ i 2) :normal has-redir true has-bg bt)
              (= ch \`) (recur (inc i) :normal has-redir true has-bg (not bt))
              (or (= ch \>) (= ch \<)) (recur (inc i) :normal true has-sub has-bg bt)
              (= ch \&)
              (cond
                (= nxt \&) (recur (+ i 2) :normal has-redir has-sub has-bg bt)
                (= nxt \>) (recur (+ i 2) :normal true has-sub has-bg bt)
                (and (pos? i) (= \> (.charAt ^String s (dec i))))
                (recur (inc i) :normal true has-sub has-bg bt)
                :else (recur (inc i) :normal has-redir has-sub true bt))
              :else (recur (inc i) :normal has-redir has-sub has-bg bt))))))))

(defn- fallback-lex! [cmd]
  (let [s (str (or cmd ""))
        {:keys [commands pipelines writes synced?]} (shell-lexer/lex s)
        flags (scan-surface-flags s)
        tokens (vec (mapcat (fn [seg]
                              (map (fn [{:keys [text quoted?]}]
                                     {:kind "word" :value text :quoted (boolean quoted?)})
                                   seg))
                            commands))
        segments (mapv (fn [seg]
                         (let [argv (mapv :text seg)]
                           {:cmd (or (first argv) "") :argv argv :redirects []}))
                       commands)
        segments* (if (and (seq writes) (seq segments))
                    (update segments (dec (count segments)) assoc :redirects (vec writes))
                    segments)]
    {:ok? true
     :engine :babashka
     :data {:tokens tokens
            :segments segments*
            :segment_count (count segments*)
            :has_pipe (boolean (some #(> (count %) 1) pipelines))
            :has_redirect (or (boolean (seq writes)) (:has-redirect flags))
            :has_subshell (or (:has-subshell flags)
                              (boolean (some #(str/includes? (:value %) "\uE001") tokens)))
            :has_background (:has-background flags)
            :unterminated_quote (or (not synced?) (:unterminated-backtick flags))}}))

(defn- cli-lex! [cmd opts]
  (let [bin (resolve-bin opts)
        timeout-ms (long (or (:timeout-ms opts) default-timeout-ms))]
    (if-not (available? opts)
      (if (:no-fallback? opts)
        {:ok? false :engine :blood :error :binary-missing :bin bin
         :err (str "binary not found: " bin)}
        (fallback-lex! cmd))
      (let [proc (p/process {:out :string :err :string}
                            bin "--json" "--" (str (or cmd "")))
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
                  {:ok? false :engine :blood :transport :cli :bin bin
                   :error :parse-error :err (ex-message e) :out out}))
              {:ok? false :engine :blood :transport :cli :bin bin :exit exit
               :err (str/trim (str (or (not-empty err) out)))})))))))

(defn lex!
  "Lex a shell command string into `{:tokens :segments :segment_count :has_pipe
  :has_redirect :has_subshell :has_background :unterminated_quote}`.
  Uses in-process Blood FFI (`:transport :ffi`) when available and `:bin` is
  not explicitly overridden; falls back to CLI (`:transport :cli`), then pure
  Babashka (`:engine :babashka`) when absent (unless `:no-fallback? true`)."
  ([cmd] (lex! cmd {}))
  ([cmd opts]
   (let [opts (or opts {})]
     (if-let [bindings (when-not (non-blank (:bin opts)) (try-ffi-bindings opts))]
       (ffi-lex! bindings cmd opts)
       (cli-lex! cmd opts)))))

(defn format-summary
  "Render a lex! receipt as concise operator text."
  [receipt]
  (if-not (:ok? receipt)
    (str "blood-shell-lexer (" (name (or (:engine receipt) :unknown)) ") failed: "
         (or (:err receipt) (:error receipt) "unknown error"))
    (let [{:keys [tokens segment_count has_pipe has_redirect
                  has_subshell has_background unterminated_quote]} (:data receipt)]
      (str "blood-shell-lexer [" (name (:engine receipt)) "]: "
           (count tokens) " tokens, " segment_count " segments | "
           "pipe=" (boolean has_pipe) " redirect=" (boolean has_redirect)
           " subshell=" (boolean has_subshell) " bg=" (boolean has_background)
           " unterminated=" (boolean unterminated_quote)))))
