(ns bb-agent.blood-unison
  "Thin Babashka adapter over the native `bloodunison` binary.

  One concern: shell out to the binary, hand back a plain receipt map.
  Zero new deps (babashka.process only) and no hidden state — every call
  resolves the binary fresh so :bin / $BLOODUNISON_BIN overrides take effect."
  (:require [babashka.process :as p]
            [clojure.string :as str]))

(def default-bin "/Users/moe/.local/bin/bloodunison")
(def default-timeout-ms 15000)

(defn- blank? [s]
  (or (nil? s) (str/blank? (str s))))

(defn resolve-bin
  "Resolve the bloodunison executable path: opts :bin, then $BLOODUNISON_BIN,
  then the default install path. Pure — opts may carry :env as a map so tests
  can exercise the env branch without touching the process environment."
  ([] (resolve-bin {}))
  ([{:keys [bin env]}]
   (let [env (or env (into {} (System/getenv)))]
     (first (remove blank? [bin (get env "BLOODUNISON_BIN") default-bin])))))

(defn- executable? [path]
  (let [f (java.io.File. (str path))]
    (and (.exists f) (.canExecute f))))

(defn available?
  "True when the resolved bloodunison binary exists and is executable."
  ([] (available? {}))
  ([opts] (executable? (resolve-bin opts))))

(defn run-cmd!
  "Run bloodunison with args. Returns {:ok? :exit :out :err :bin}.
  Absent binary is not an exception: {:ok? false :error :binary-missing}.
  A hung binary is bounded by :timeout (default 15000ms) -> :error :timeout."
  [args opts]
  (let [bin (resolve-bin opts)
        bin (str bin)
        timeout-ms (or (:timeout opts) default-timeout-ms)
        argv (into [bin] (map str args))]
    (if-not (executable? bin)
      {:ok? false :error :binary-missing :exit nil :out "" :err "" :bin bin}
      (try
        (let [proc (apply p/process {:out :string :err :string} argv)
              r (deref proc timeout-ms ::timeout)]
          (if (= ::timeout r)
            (do
              (try (p/destroy-tree proc) (catch Exception _ nil))
              {:ok? false :error :timeout :exit nil :out "" :err (str "Timed out after " timeout-ms "ms") :bin bin})
            (let [exit (long (or (:exit r) 1))]
              {:ok? (zero? exit)
               :exit exit
               :out (or (:out r) "")
               :err (or (:err r) "")
               :bin bin})))
        (catch Exception e
          (let [msg (or (ex-message e) (str e))]
            {:ok? false
             :error (if (re-find #"(?i)time(d)?\s*out" msg) :timeout :exception)
             :exit nil :out "" :err msg :bin bin}))))))

;; ---------------------------------------------------------------------------
;; Pure arg builders — the wire shape, testable without a binary
;; ---------------------------------------------------------------------------

(defn version-args [] ["version"])
(defn eval-args [expr] ["eval" (str expr)])
(defn type-args [expr] ["type" (str expr)])
(defn hash-args [expr] ["hash" (str expr)])
(defn format-args [expr] ["format" (str expr)])
(defn lsp-diag-args [file] ["lsp-diag" (str file)])
(defn verify-args [name source] ["verify" (str name) (str source)])
(defn metrics-args
  ([] ["metrics"])
  ([name value] ["metrics" (str name) (str value)]))

;; ---------------------------------------------------------------------------
;; Ergonomic wrappers wrapping the binary
;; ---------------------------------------------------------------------------

(defn version
  ([] (version {}))
  ([opts] (run-cmd! (version-args) opts)))

(defn eval-expr
  ([expr] (eval-expr expr {}))
  ([expr opts] (run-cmd! (eval-args expr) opts)))

(defn type-expr
  ([expr] (type-expr expr {}))
  ([expr opts] (run-cmd! (type-args expr) opts)))

(defn hash-expr
  ([expr] (hash-expr expr {}))
  ([expr opts] (run-cmd! (hash-args expr) opts)))

(defn format-expr
  ([expr] (format-expr expr {}))
  ([expr opts] (run-cmd! (format-args expr) opts)))

(defn lsp-diag
  ([file] (lsp-diag file {}))
  ([file opts] (run-cmd! (lsp-diag-args file) opts)))

(defn verify
  ([name source] (verify name source {}))
  ([name source opts] (run-cmd! (verify-args name source) opts)))

(defn metrics
  ([] (metrics {}))
  ([opts] (run-cmd! (metrics-args) opts))
  ([name value] (metrics name value {}))
  ([name value opts] (run-cmd! (metrics-args name value) opts)))

(defn out-trim
  "Receipt stdout, trimmed — what the text verbs actually emit."
  [receipt]
  (str/trim (or (:out receipt) "")))
