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

(defn- read-line-of
  "Read one line from a REPL pipe with a hard deadline. Returns
   :line on success, :timeout when the clock runs out, :eof when the
   process closed stdout - the last two mean the pipe is no longer trusted."
  [^BufferedReader reader timeout-ms]
  (let [fut (future (.readLine reader))
        raw (deref fut timeout-ms ::timeout)]
    (cond
      (= ::timeout raw)
      (do
        (future-cancel fut)
        {:status :timeout
         :err (str "Timed out waiting for REPL response after " timeout-ms "ms")})

      (nil? raw) {:status :eof}
      :else {:status :ok :line raw})))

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
             (let [res (read-line-of reader timeout-ms)]
               (case (:status res)
                 :ok (let [parsed (parse-ndjson-line (:line res))]
                       (assoc parsed
                              :ok? (boolean (:ok parsed))
                              :engine :bloodunison
                              :result parsed))

                 :eof (do
                        (reset! (:closed? session) true)
                        {:ok? false
                         :engine :bloodunison
                         :error :eof
                         :err "REPL process closed stdout"})

                 {:ok? false
                  :engine :bloodunison
                  :error :timeout
                  :err (:err res)}))
             (catch Exception e
               {:ok? false
                :engine :bloodunison
                :error :exception
                :err (or (ex-message e) (str e))}))))))))

(def ^:private flush-counter (atom 0))

(defn- fail-batch
  "Uniform `send-lines!` failure value, carrying whatever replies did arrive."
  [kw msg acc]
  {:ok? false
   :engine :bloodunison
   :error kw
   :err msg
   :results (vec acc)})

(defn- clean-reqs
  "Keep the `[id line]` pairs that carry both parts, coerced to strings. A blank
  line is dropped here: the REPL answers it with nothing, which is
  indistinguishable from a dead pipe."
  [reqs]
  (into []
        (comp (filter (fn [pair] (and (vector? pair) (>= (count pair) 2))))
              (map (fn [[id line]] [(str id) (str line)]))
              (remove (fn [[id line]] (or (blank? id) (blank? line)))))
        (or reqs [])))

(defn- drain-batch
  "Read `limit` NDJSON replies back from `session`, validating each id against
  `requested`. The final frame must be the sentinel `flush-id`; its reply is
  checked and dropped, so it never reaches the caller."
  [session limit reqs requested flush-id timeout-ms]
  (let [^BufferedReader reader (:reader session)]
    (loop [j 0 acc [] seen #{}]
      (let [res (read-line-of reader timeout-ms)
            last? (= (inc j) limit)]
        (cond
          (= :timeout (:status res))
          (fail-batch :timeout
                      (str (:err res) " (waiting for reply " (inc j)
                           " of " limit ")")
                      acc)

          (= :eof (:status res))
          (do
            (reset! (:closed? session) true)
            (fail-batch :eof
                        (str "REPL process closed stdout after " j
                             " of " limit " replies")
                        acc))

          (nil? (:line res))
          (fail-batch :desync
                      (str "blank reply where record " (inc j)
                           " of " limit " was expected")
                      acc)

          last?
          (let [parsed (parse-ndjson-line (:line res))
                got (:id parsed)]
            (if (= got flush-id)
              {:ok? true
               :engine :bloodunison
               :results acc
               :flushed? true}
              (fail-batch :desync
                          (str "sentinel reply carried id " (pr-str got)
                               " instead of " (pr-str flush-id))
                          acc)))

          :else
          (let [parsed (parse-ndjson-line (:line res))
                got (:id parsed)]
            (cond
              (nil? parsed)
              (fail-batch :desync
                          (str "reply " (inc j) " of " limit
                               " was not a JSON object: " (pr-str (:line res)))
                          acc)

              (not (contains? requested got))
              (fail-batch :desync
                          (str "reply carried an unrequested id " (pr-str got)
                               " where request id "
                               (pr-str (first (nth reqs j))) " was expected")
                          acc)

              (contains? seen got)
              (fail-batch :desync
                          (str "duplicate reply for id " (pr-str got))
                          acc)

              :else
              (recur (inc j) (conj acc parsed) (conj seen got)))))))))

(defn send-lines!
  "Write every `[id line]` pair in `reqs` to a persistent REPL `session` as one
  tagged NDJSON batch followed by a single sentinel frame, then read the replies
  back under one lock. Returns `{:ok? true :results [...]}` in request order, or
  `{:ok? false :error kw :err s :results partial}` when the pipe stops answering.

  Native resync only answers a stranded form once a zero-depth line follows it, so
  a batch must never end on its last real frame: without a sentinel an unbalanced
  line such as `(+ 1` leaves us reading alone until the timeout fires. The sentinel
  carries its own id, is verified, and is discarded.

  Failure keywords: `:session-closed`, `:timeout`, `:eof`, `:desync` (a reply whose
  id was unrequested, duplicated or unparsable) and `:exception`. On `:eof` the
  session is marked closed. Callers match replies by `:id`, never by arrival
  position. The batch is one `.write` plus one `.flush`, so the REPL holds every
  frame before the first read - that is what removes the per-line deadlock."
  ([session reqs] (send-lines! session reqs {}))
  ([session reqs opts]
   (if-not (open-session? session)
     (fail-batch :session-closed "REPL session is closed or invalid" [])
     (let [reqs (clean-reqs reqs)
           requested (into #{} (map first) reqs)]
       (if (empty? reqs)
         {:ok? true :engine :bloodunison :results [] :flushed? false}
         (let [timeout-ms (long (or (:timeout-ms opts)
                                    (:timeout opts)
                                    (:timeout-ms session)
                                    default-timeout-ms))
               flush-id (str "bu-flush-" (swap! flush-counter inc)
                             "-" (System/currentTimeMillis))
               frames (conj (mapv (fn [[id line]] (json/generate-string {:id id :expr line}))
                                  reqs)
                            (json/generate-string {:id flush-id :expr "0"}))
               limit (count frames)
               ^BufferedWriter writer (:writer session)
               ^Object lock (:lock session)]
           (locking lock
             (if @(:closed? session)
               (fail-batch :session-closed "REPL session is closed" [])
               (try
                 (.write writer (str (str/join "\n" frames) "\n"))
                 (.flush writer)
                 (drain-batch session limit reqs requested flush-id timeout-ms)
                 (catch Exception e
                   (fail-batch :exception (or (ex-message e) (str e)) [])))))))))))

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
