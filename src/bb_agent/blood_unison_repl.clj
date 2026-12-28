(ns bb-agent.blood-unison-repl
  "Babashka adapter for the persistent `bloodunison repl --json` NDJSON REPL.

  Provides both:
  - `eval-session!` for one-shot batch evaluation of a sequence of REPL lines
    over stdin/stdout.
  - `start-repl!` / `send-line!` / `stop-repl!` for a long-lived interactive
    process keeping stdin/stdout open via BufferedReader/BufferedWriter so
    repeated `send-line!` calls run in sub-millisecond time with persistent
    `(define ...)`, `(require \"...\" :reload)`, maps, and host I/O."
  (:require [babashka.process :as p]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io BufferedReader BufferedWriter File InputStreamReader OutputStreamWriter]
           [java.nio.charset StandardCharsets]))

(def bin-env-var "BLOODUNISON_BIN")
(def default-timeout-ms 15000)

(defn default-bin
  "Default install path for the `bloodunison` native binary."
  []
  (str (or (System/getProperty "user.home") (System/getenv "HOME"))
       "/.local/bin/bloodunison"))

(defn- blank? [s]
  (or (nil? s) (str/blank? (str s))))

(defn resolve-bin
  "Resolve the `bloodunison` executable path: `(:bin opts)` > `$BLOODUNISON_BIN`
  > `~/.local/bin/bloodunison`. Pure when `:env` (or 2nd arg) is supplied."
  ([] (resolve-bin {}))
  ([opts]
   (let [env (or (when (map? opts) (:env opts))
                 (into {} (System/getenv)))]
     (resolve-bin opts env)))
  ([opts env]
   (let [bin (when (map? opts) (:bin opts))]
     (first (remove blank? [bin (get env bin-env-var) (default-bin)])))))

(defn- executable? [path]
  (let [f (File. ^String (str path))]
    (and (.exists f) (.isFile f) (.canExecute f))))

(defn available?
  "True when the resolved `bloodunison` binary exists and is an executable file."
  ([] (available? {}))
  ([opts] (executable? (resolve-bin opts))))

(defn repl-args
  "CLI arguments passed to `bloodunison` for NDJSON REPL mode."
  []
  ["repl" "--json"])

;; ---------------------------------------------------------------------------
;; Pure NDJSON response parsing
;; ---------------------------------------------------------------------------

(def ^:private response-defaults
  {:ok nil
   :kind nil
   :output nil
   :type nil
   :hash nil
   :error nil})

(defn- normalize-response [parsed]
  (if (map? parsed)
    (merge response-defaults parsed)
    {:ok false
     :kind "parse-error"
     :output nil
     :type nil
     :hash nil
     :error (str "expected JSON object, got: " (pr-str parsed))}))

(defn parse-ndjson-line
  "Parse a single NDJSON line from `bloodunison repl --json` into
  `{:ok :kind :output :type :hash :error}`. Returns nil for blank lines and
  a structured error map for malformed JSON."
  [line]
  (let [trimmed (str/trim (str (or line "")))]
    (when-not (str/blank? trimmed)
      (try
        (normalize-response (json/parse-string trimmed true))
        (catch Exception e
          {:ok false
           :kind "parse-error"
           :output nil
           :type nil
           :hash nil
           :error (str "invalid JSON: " (or (ex-message e) (str e)))
           :raw trimmed})))))

(defn parse-ndjson-lines
  "Parse newline-delimited JSON output into a vector of normalized response
  maps `{:ok :kind :output :type :hash :error}`. Blank lines are skipped."
  [text]
  (if (blank? text)
    []
    (->> (str/split-lines (str text))
         (keep parse-ndjson-line)
         vec)))

;; ---------------------------------------------------------------------------
;; Batch session evaluation
;; ---------------------------------------------------------------------------

(defn- format-stdin [lines]
  (if (seq lines)
    (str (str/join "\n" (map str lines)) "\n")
    ""))

(defn eval-session!
  "Run `bloodunison repl --json` over a sequence of `lines` sent on stdin.
  Returns `{:ok? true :engine :bloodunison :exit 0 :results [...] :err ... :bin ...}`
  on success, or a structured `{:ok? false :engine :bloodunison :error ...}` map
  when the binary is missing, exits non-zero, or times out."
  ([lines] (eval-session! lines {}))
  ([lines opts]
   (let [opts (or opts {})
         bin (str (resolve-bin opts))
         timeout-ms (long (or (:timeout-ms opts) (:timeout opts) default-timeout-ms))]
     (if-not (executable? bin)
       {:ok? false
        :engine :bloodunison
        :error :binary-missing
        :exit nil
        :results []
        :err (str "binary not found: " bin)
        :bin bin}
       (try
         (let [proc-opts (cond-> {:in (format-stdin lines)
                                  :out :string
                                  :err :string}
                           (:dir opts) (assoc :dir (str (:dir opts)))
                           (:extra-env opts) (assoc :extra-env (:extra-env opts)))
               proc (apply p/process proc-opts bin (repl-args))
               res (deref proc timeout-ms ::timeout)]
           (if (= ::timeout res)
             (do
               (try (p/destroy-tree proc) (catch Exception _ nil))
               {:ok? false
                :engine :bloodunison
                :error :timeout
                :exit nil
                :results []
                :err (str "Timed out after " timeout-ms "ms")
                :bin bin})
             (let [exit (long (or (:exit res) 1))
                   out (or (:out res) "")
                   err (or (:err res) "")
                   results (parse-ndjson-lines out)]
               (if (zero? exit)
                 {:ok? true
                  :engine :bloodunison
                  :exit 0
                  :results results
                  :err err
                  :bin bin}
                 {:ok? false
                  :engine :bloodunison
                  :error :nonzero-exit
                  :exit exit
                  :results results
                  :out out
                  :err err
                  :bin bin}))))
         (catch Exception e
           {:ok? false
            :engine :bloodunison
            :error :exception
            :exit nil
            :results []
            :err (or (ex-message e) (str e))
            :bin bin}))))))

;; ---------------------------------------------------------------------------
;; Persistent interactive REPL session
;; ---------------------------------------------------------------------------

(defn start-repl!
  "Start a persistent `bloodunison repl --json` process keeping stdin/stdout
  open via BufferedWriter/BufferedReader. Returns a session map with `:ok? true`
  on success, or `{:ok? false :engine :bloodunison :error ...}` on failure."
  ([] (start-repl! {}))
  ([opts]
   (let [opts (or opts {})
         bin (str (resolve-bin opts))
         timeout-ms (long (or (:timeout-ms opts) (:timeout opts) default-timeout-ms))]
     (if-not (executable? bin)
       {:ok? false
        :engine :bloodunison
        :error :binary-missing
        :err (str "binary not found: " bin)
        :bin bin}
       (try
         (let [proc-opts (cond-> {:err :string}
                           (:dir opts) (assoc :dir (str (:dir opts)))
                           (:extra-env opts) (assoc :extra-env (:extra-env opts)))
               proc (apply p/process proc-opts bin (repl-args))
               writer (BufferedWriter.
                       (OutputStreamWriter. (:in proc) StandardCharsets/UTF_8))
               reader (BufferedReader.
                       (InputStreamReader. (:out proc) StandardCharsets/UTF_8))]
           {:ok? true
            :engine :bloodunison
            :bin bin
            :proc proc
            :writer writer
            :reader reader
            :closed? (atom false)
            :lock (Object.)
            :timeout-ms timeout-ms})
         (catch Exception e
           {:ok? false
            :engine :bloodunison
            :error :exception
            :err (or (ex-message e) (str e))
            :bin bin}))))))

(defn- open-session? [session]
  (and (map? session)
       (true? (:ok? session))
       (some? (:writer session))
       (some? (:reader session))
       (some? (:closed? session))
       (not @(:closed? session))))

(defn send-line!
  "Send a single line to a persistent REPL `session` and read back its parsed
  NDJSON response map. Thread-safe per session via `:lock`."
  ([session line] (send-line! session line {}))
  ([session line opts]
   (if-not (open-session? session)
     {:ok? false
      :engine :bloodunison
      :error :session-closed
      :err "REPL session is closed or invalid"}
     (let [timeout-ms (long (or (:timeout-ms opts)
                                (:timeout opts)
                                (:timeout-ms session)
                                default-timeout-ms))
           ^BufferedWriter writer (:writer session)
           ^BufferedReader reader (:reader session)
           lock (:lock session)
           payload (str (str/replace (str (or line "")) #"[\r\n]+$" "") "\n")]
       (locking lock
         (if @(:closed? session)
           {:ok? false
            :engine :bloodunison
            :error :session-closed
            :err "REPL session is closed"}
           (try
             (.write writer payload)
             (.flush writer)
             (let [fut (future (.readLine reader))
                   raw (deref fut timeout-ms ::timeout)]
               (cond
                 (= ::timeout raw)
                 (do
                   (future-cancel fut)
                   {:ok? false
                    :engine :bloodunison
                    :error :timeout
                    :err (str "Timed out waiting for REPL response after " timeout-ms "ms")})

                 (nil? raw)
                 (do
                   (reset! (:closed? session) true)
                   {:ok? false
                    :engine :bloodunison
                    :error :eof
                    :err "REPL process closed stdout"})

                 :else
                 (let [parsed (parse-ndjson-line raw)]
                   (assoc parsed
                          :ok? (boolean (:ok parsed))
                          :engine :bloodunison
                          :result parsed))))
             (catch Exception e
               {:ok? false
                :engine :bloodunison
                :error :exception
                :err (or (ex-message e) (str e))}))))))))

(defn stop-repl!
  "Gracefully close stdin/stdout and terminate a persistent REPL `session`.
  Idempotent."
  [session]
  (if-not (and (map? session) (:closed? session))
    {:ok? true
     :engine :bloodunison
     :stopped? true
     :already-stopped? true}
    (if (compare-and-set! (:closed? session) false true)
      (let [^BufferedWriter writer (:writer session)
            ^BufferedReader reader (:reader session)
            proc (:proc session)]
        (try (when writer (.close writer)) (catch Exception _ nil))
        (try (when reader (.close reader)) (catch Exception _ nil))
        (let [res (when proc (deref proc 500 ::still-alive))]
          (when (and proc (= ::still-alive res))
            (try (p/destroy-tree proc) (catch Exception _ nil)))
          {:ok? true
           :engine :bloodunison
           :stopped? true
           :exit (when (map? res) (:exit res))}))
      {:ok? true
       :engine :bloodunison
       :stopped? true
       :already-stopped? true})))
