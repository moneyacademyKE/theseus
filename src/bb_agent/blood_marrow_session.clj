(ns bb-agent.blood-marrow-session
  "Persistent warm sessions over `bloodunison marrow --json` NDJSON pipes.

  Keeps a pool of warm `bloodunison marrow --json` processes keyed by
  `:session-id` or canonical workspace directory (`:cwd` / `:dir`), with
  least-recently-used eviction (`max-sessions`), idle TTL (`default-idle-ms`),
  per-session write/read locking, and clean teardown (`close!`, `close-all!`).

  Protocol: one non-blank line sent on stdin produces one NDJSON object on
  stdout:
    {\"ok\":bool,\"output\":\"...\",\"error\":\"...\",\"prompt\":\"...\",\"escrow\":N}
  Blank lines are never sent (Marrow is silent on blank input, which would burn
  a full timeout). Timeout or EOF destroys and evicts the session (`:poisoned?`)
  so no stale queued response can corrupt a subsequent call."
  (:refer-clojure :exclude [reset!])
  (:require [babashka.process :as p]
            [bb-agent.blood-marrow :as marrow]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io BufferedReader BufferedWriter File InputStreamReader OutputStreamWriter]
           [java.nio.charset StandardCharsets]))

(def default-timeout-ms
  "Default per-call read deadline in milliseconds."
  15000)

(def default-idle-ms
  "Destroy a pooled session idle for longer than this."
  300000)

(def max-sessions
  "Hard cap on warm Marrow processes held by one Theseus instance."
  4)

(def ^:private pool (atom {}))
(def ^:private pool-lock (Object.))

(defn- now [] (System/currentTimeMillis))

(defn available?
  "True when a `bloodunison` executable is resolved and runnable."
  ([] (marrow/available?))
  ([opts] (marrow/available? opts))
  ([opts env] (marrow/available? opts env)))

(defn canon-dir
  "Absolute canonical path for `dir`; nil falls back to the JVM working dir."
  [dir]
  (let [d (str (or dir (System/getProperty "user.dir") "default"))]
    (try (.getCanonicalPath (File. d))
         (catch Exception _ d))))

(defn session-key
  "Pool key for a request: explicit `:session-id` when provided, otherwise the
  canonical lower-cased `:cwd` / `:dir` workspace directory."
  [opts]
  (let [opts (if (string? opts) {:session-id opts} (or opts {}))
        sid (:session-id opts)]
    (if (and sid (not (str/blank? (str sid))))
      (str "sid:" (str/trim (str sid)))
      (str/lower-case (canon-dir (or (:cwd opts) (:dir opts)))))))

(defn- name-or-str
  "Coerce a symbol, keyword, or string to its string representation."
  [x]
  (cond
    (keyword? x) (name x)
    (symbol? x) (name x)
    :else (str x)))

(defn- sanitize-line
  "Normalize an input expression to a single non-empty line for NDJSON framing,
  or return nil when the input is blank."
  [line]
  (let [s (str (or line ""))
        trimmed-end (str/replace s #"[\r\n]+$" "")]
    (when-not (str/blank? trimmed-end)
      (str/replace trimmed-end #"[\r\n]+" " "))))

(defn parse-ndjson-line
  "Parse one NDJSON line from `bloodunison marrow --json` into a normalized map."
  [line]
  (let [trimmed (str/trim (str (or line "")))]
    (when-not (str/blank? trimmed)
      (try
        (let [parsed (json/parse-string trimmed true)]
          (if (map? parsed)
            {:ok? (boolean (:ok parsed))
             :output (str (or (:output parsed) ""))
             :error (str (or (:error parsed) ""))
             :prompt (str (or (:prompt parsed) ""))
             :escrow (long (or (:escrow parsed) 0))}
            {:ok? false
             :output ""
             :error (str "expected JSON object, got: " (pr-str parsed))
             :prompt ""
             :escrow 0}))
        (catch Exception e
          {:ok? false
           :output ""
           :error (str "invalid JSON: " (or (ex-message e) (str e)))
           :prompt ""
           :escrow 0
           :raw trimmed})))))

(defn- start-proc!
  "Spawn a persistent `bloodunison marrow --json` process."
  [opts]
  (let [opts (or opts {})
        bin (marrow/resolve-bin opts)
        timeout-ms (long (or (:timeout-ms opts) (:timeout opts) default-timeout-ms))]
    (if-not (and bin (marrow/available? opts))
      {:ok? false
       :error :binary-missing
       :err (str "binary not found: " (or bin (marrow/default-bin)))
       :bin bin}
      (try
        (let [dir (or (:cwd opts) (:dir opts))
              proc-opts (cond-> {:err :string}
                          dir (assoc :dir (str dir))
                          (:extra-env opts) (assoc :extra-env (:extra-env opts)))
              proc (p/process proc-opts bin "marrow" "--json")
              writer (BufferedWriter.
                      (OutputStreamWriter. (:in proc) StandardCharsets/UTF_8))
              reader (BufferedReader.
                      (InputStreamReader. (:out proc) StandardCharsets/UTF_8))]
          {:ok? true
           :bin bin
           :proc proc
           :writer writer
           :reader reader
           :closed? (atom false)
           :lock (Object.)
           :timeout-ms timeout-ms})
        (catch Exception e
          {:ok? false
           :error :exception
           :err (or (ex-message e) (str e))
           :bin bin})))))

(defn- stop-proc!
  "Gracefully close stdin/stdout and terminate a Marrow process. Idempotent."
  [session]
  (when (and (map? session) (:closed? session))
    (when (compare-and-set! (:closed? session) false true)
      (let [^BufferedWriter writer (:writer session)
            ^BufferedReader reader (:reader session)
            proc (:proc session)]
        (try (when writer (.close writer)) (catch Exception _ nil))
        (try (when reader (.close reader)) (catch Exception _ nil))
        (let [res (when proc (deref proc 500 ::still-alive))]
          (when (and proc (= ::still-alive res))
            (try (p/destroy-tree proc) (catch Exception _ nil))))))))

(defn- dead-entry?
  [entry]
  (let [closed (when (map? entry) (:closed? (:session entry)))]
    (or (nil? entry)
        (nil? (:session entry))
        (boolean (and (instance? clojure.lang.Atom closed) @closed)))))

(defn- evict-overflow!
  "Keep the pool inside `max-sessions` by destroying least-recently-used entries,
  never the one just created."
  [keep-key]
  (let [entries (vals @pool)
        over (- (count entries) max-sessions)]
    (when (pos? over)
      (->> entries
           (remove #(= (:key %) keep-key))
           (sort-by :last-used)
           (take over)
           (run! (fn [e]
                   (stop-proc! (:session e))
                   (swap! pool dissoc (:key e))))))))

(defn- start-entry!
  [k opts]
  (let [s (start-proc! opts)]
    (when (:ok? s)
      (swap! pool assoc k {:key k
                           :session s
                           :bin (:bin s)
                           :created-at (now)
                           :last-used (now)
                           :calls 0})
      (evict-overflow! k))
    s))

(defn- acquire!
  "Return `{:entry e :restarted? bool}`, or `{:start-failure m :restarted? true}`."
  [opts]
  (let [k (session-key opts)
        idle-ms (long (or (:idle-ms opts) default-idle-ms))
        req-bin (when (map? opts) (:bin opts))]
    (locking pool-lock
      (let [entry (get @pool k)
            idle (when entry (- (now) (:last-used entry)))
            bin-mismatch? (and entry req-bin (not= (str req-bin) (str (:bin entry))))]
        (if (and entry
                 (not (dead-entry? entry))
                 (not bin-mismatch?)
                 (not (pos? (- idle idle-ms))))
          {:entry entry :restarted? false}
          (do
            (when entry (stop-proc! (:session entry)))
            (swap! pool dissoc k)
            (let [s (start-entry! k opts)]
              (if (:ok? s)
                {:entry (get @pool k) :restarted? true}
                {:start-failure s :restarted? true}))))))))

(defn- read-line-of
  [^BufferedReader reader timeout-ms]
  (let [fut (future (.readLine reader))
        raw (deref fut timeout-ms ::timeout)]
    (cond
      (= ::timeout raw)
      (do
        (future-cancel fut)
        {:status :timeout
         :err (str "Timed out waiting for marrow response after " timeout-ms "ms")})

      (nil? raw) {:status :eof}
      :else {:status :ok :line raw})))

(defn- elapsed-ms [t0]
  (/ (double (- (System/nanoTime) t0)) 1000000.0))

(defn- poison!
  [k entry]
  (stop-proc! (:session entry))
  (swap! pool dissoc k))

(defn eval!
  "Send one line to a warm persistent `bloodunison marrow --json` session and
  read one NDJSON response line.

  Returns `{:ok? :output :error :prompt :escrow :ms}` on normal evaluation, or
  `{:ok? false :error :binary-missing ...}` when `bloodunison` is absent."
  ([expr] (eval! expr {}))
  ([expr opts]
   (let [opts (if (string? opts) {:session-id opts} (or opts {}))
         line (sanitize-line expr)]
     (if-not line
       {:ok? false
        :output ""
        :error "blank line not sent: marrow --json is silent on blank input"
        :prompt ""
        :escrow 0
        :ms 0.0
        :skipped? true}
       (let [{:keys [entry start-failure]} (acquire! opts)]
         (if start-failure
           {:ok? false
            :error (:error start-failure)
            :err (:err start-failure)
            :output ""
            :prompt ""
            :escrow 0
            :ms 0.0}
           (let [k (:key entry)
                 sess (:session entry)
                 timeout-ms (long (or (:timeout-ms opts)
                                      (:timeout opts)
                                      (:timeout-ms sess)
                                      default-timeout-ms))
                 ^BufferedWriter writer (:writer sess)
                 ^BufferedReader reader (:reader sess)
                 lock (:lock sess)
                 t0 (System/nanoTime)]
             (locking lock
               (if @(:closed? sess)
                 {:ok? false
                  :error :session-closed
                  :err "marrow session is closed"
                  :output ""
                  :prompt ""
                  :escrow 0
                  :ms (elapsed-ms t0)}
                 (try
                   (.write writer (str line "\n"))
                   (.flush writer)
                   (let [res (read-line-of reader timeout-ms)
                         ms (elapsed-ms t0)]
                     (case (:status res)
                       :ok (let [parsed (or (parse-ndjson-line (:line res))
                                            {:ok? false
                                             :output ""
                                             :error "blank NDJSON line from marrow"
                                             :prompt ""
                                             :escrow 0})]
                             (swap! pool update-in [k :calls] (fnil inc 0))
                             (swap! pool assoc-in [k :last-used] (now))
                             (assoc parsed :ms ms))

                       :eof (do
                              (poison! k entry)
                              {:ok? false
                               :error :eof
                               :err "marrow process closed stdout"
                               :output ""
                               :prompt ""
                               :escrow 0
                               :ms ms
                               :poisoned? true})

                       (do
                         (poison! k entry)
                         {:ok? false
                          :error :timeout
                          :err (:err res)
                          :output ""
                          :prompt ""
                          :escrow 0
                          :ms ms
                          :poisoned? true})))
                   (catch Exception e
                     (poison! k entry)
                     {:ok? false
                      :error :exception
                      :err (or (ex-message e) (str e))
                      :output ""
                      :prompt ""
                      :escrow 0
                      :ms (elapsed-ms t0)
                      :poisoned? true})))))))))))

;; ---------------------------------------------------------------------------
;; Convenience wrappers for Marrow commands
;; ---------------------------------------------------------------------------

(defn doc!
  "Inspect type, hash, linearity, and provenance of `sym` (`:doc <sym>`)."
  ([sym] (doc! sym {}))
  ([sym opts] (eval! (str ":doc " (name-or-str sym)) opts)))

(defn where!
  "Report file or session provenance and hash of `sym` (`:where <sym>`)."
  ([sym] (where! sym {}))
  ([sym opts] (eval! (str ":where " (name-or-str sym)) opts)))

(defn callers!
  "List callers referencing `sym` (`:callers <sym>`)."
  ([sym] (callers! sym {}))
  ([sym opts] (eval! (str ":callers " (name-or-str sym)) opts)))

(defn xray!
  "Inspect layout, size, alignment, mode, and linearity (`:xray <expr|sym>`)."
  ([expr-or-sym] (xray! expr-or-sym {}))
  ([expr-or-sym opts] (eval! (str ":xray " (name-or-str expr-or-sym)) opts)))

(defn load-file!
  "Load a `.bu` file into live Marrow state (`:load <file>`)."
  ([path] (load-file! path {}))
  ([path opts] (eval! (str ":load " path) opts)))

(defn break!
  "Arm a breakpoint on `sym` (`:break <sym>`), or list breakpoints (`:break`)."
  ([] (eval! ":break" {}))
  ([sym-or-opts]
   (if (map? sym-or-opts)
     (eval! ":break" sym-or-opts)
     (eval! (str ":break " (name-or-str sym-or-opts)) {})))
  ([sym opts] (eval! (str ":break " (name-or-str sym)) opts)))

(defn fork!
  "Fork the current suspended Marrow branch (`:fork`)."
  ([] (fork! {}))
  ([opts] (eval! ":fork" opts)))

(defn back!
  "Return to the parent forked branch (`:back`)."
  ([] (back! {}))
  ([opts] (eval! ":back" opts)))

(defn reset!
  "Reset the Marrow session state (`:reset`)."
  ([] (reset! {}))
  ([opts] (eval! ":reset" opts)))

;; ---------------------------------------------------------------------------
;; Pool inspection and teardown
;; ---------------------------------------------------------------------------

(defn sessions
  "Live pooled Marrow sessions, least-idle first."
  []
  (->> (vals @pool)
       (remove dead-entry?)
       (map (fn [e] {:key (:key e)
                     :bin (:bin e)
                     :calls (:calls e)
                     :idle-ms (- (now) (:last-used e))}))
       (sort-by :idle-ms)
       vec))

(defn close!
  "Destroy the pooled session matching `opts` (`:session-id` / `:cwd` / `:dir`).
  Idempotent."
  ([] (close! {}))
  ([opts]
   (let [k (session-key opts)]
     (locking pool-lock
       (if-let [entry (get @pool k)]
         (do
           (stop-proc! (:session entry))
           (swap! pool dissoc k)
           {:ok? true :engine :bloodunison-marrow :closed? true :key k})
         {:ok? true
          :engine :bloodunison-marrow
          :closed? true
          :already-closed? true
          :key k})))))

(defn close-all!
  "Destroy every pooled Marrow session. Idempotent."
  []
  (locking pool-lock
    (let [entries (vals @pool)]
      (run! (fn [e]
              (stop-proc! (:session e))
              (swap! pool dissoc (:key e)))
            entries)
      {:ok? true :engine :bloodunison-marrow :closed (count entries)})))
