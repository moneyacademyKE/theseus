(ns bb-agent.blood-unison-session
  "Sticky sessions over `bloodunison repl --json` - the `repl_eval` shape, native lane.

  One concern: keep a warm native REPL process per workspace directory so a
  `(define ...)` made in one call is still in scope on the next. The batch lane
  `bb-agent.blood-unison-repl/eval-session!` spawns a fresh process per call, so
  bindings never survive - measured on v0.2.0: `(define zzq 41)` in one call, then
  `zzq` in the next, comes back `no definition found for zzq`. The persistent
  primitives (`start-repl!` / `send-line!` / `stop-repl!`) already existed with
  tests but had no production caller; this ns is that caller.

  Pool discipline follows `bb-agent.repl-session`: one keyed atom, a hard cap with
  least-recently-used eviction, an idle TTL, and a single lock around startup.

  Two hazards this ns owns, both measured against the installed binary:
  - an unbalanced opening paren makes the REPL swallow every following line until
    EOF and emit ONE parse error, so unbalanced input is refused with its own
    per-line verdict instead of being sent (`:skipped?`);
  - a timed-out or dead reply may still be queued in the pipe, which desynchronises
    every later read, so such a session is destroyed and never reused
    (`:poisoned?`).

  Invariant: one receipt per input line, always, carrying `:n` and `:input`. No
  caller can mistake a line that never ran for a line that passed."
  (:require [bb-agent.blood-unison-repl :as ur]
            [clojure.string :as str])
  (:import [java.io File]))

(def default-idle-ms
  "Destroy a pooled session idle for longer than this."
  300000)

(def max-sessions
  "Hard cap on warm native REPL processes held by one Theseus instance."
  4)

(def lost-replies
  "Adapter failure values that mean the pipe can no longer be trusted."
  #{:timeout :eof})

(def quote-char (char 34))
(def backslash-char (char 92))
(def slash-char (char 47))
(def dash-char (char 45))

(def openers
  "Opening brackets whose imbalance would swallow the tail."
  (set (map char [40 91 123])))

(def closers
  "Closing brackets. Net-negative depth stays sendable: a stray closer errors on
  its own and the following line still evaluates."
  (set (map char [41 93 125])))

(def ^:private pool (atom {}))
(def ^:private pool-lock (Object.))

(defn- now [] (System/currentTimeMillis))

(defn canon-dir
  "Absolute canonical path for `dir`; nil falls back to the JVM working dir, and an
  unresolvable path is returned as-is rather than throwing."
  [dir]
  (let [d (str (or dir (System/getProperty "user.dir") "default"))]
    (try (.getCanonicalPath (File. d))
         (catch Exception _ d))))

(defn session-key
  "Pool key for a request: the canonical, lower-cased workspace directory."
  [opts]
  (str/lower-case (canon-dir (:dir (or opts {})))))

(defn form-depth
  "Net bracket depth of one REPL line, ignoring brackets inside a string literal or
  after a `//` or `--` line comment. `:mode` is `:code`, `:string` or `:comment`;
  an unterminated string ends in `:string`. Pure - verified live over 13 inputs
  including an escaped quote inside a string and a commented-out opener."
  [line]
  (let [s (str line)
        n (count s)]
    (loop [i 0 depth 0 mode :code]
      (cond
        (>= i n)
        {:depth depth :mode mode}

        (= mode :string)
        (if (= (.charAt s i) backslash-char)
          (recur (+ i 2) depth :string)
          (recur (inc i) depth (if (= (.charAt s i) quote-char) :code :string)))

        (= mode :comment)
        {:depth depth :mode :comment}

        :else
        (let [c (.charAt s i)
              d (when (< (inc i) n) (.charAt s (inc i)))]
          (cond
            (= c quote-char) (recur (inc i) depth :string)
            (and (= c slash-char) (= d slash-char)) {:depth depth :mode :comment}
            (and (= c dash-char) (= d dash-char)) {:depth depth :mode :comment}
            (openers c) (recur (inc i) (inc depth) :code)
            (closers c) (recur (inc i) (dec depth) :code)
            :else (recur (inc i) depth :code)))))))

(defn sendable?
  "True when `line` may be sent without risking the swallowed-tail failure: no
  unclosed opener, and no string left unterminated."
  [line]
  (let [{:keys [depth mode]} (form-depth line)]
    (and (not (pos? depth)) (not= :string mode))))

(defn- dead-entry?
  "True when the entry is absent or its process has already closed stdout."
  [entry]
  (let [closed (when (map? entry) (:closed? (:session entry)))]
    (or (nil? entry)
        (nil? (:session entry))
        (boolean (and (instance? clojure.lang.Atom closed) @closed)))))

(defn- close-entry!
  "Terminate a pooled session's process. Swallowing here is deliberate: teardown
  must not be the reason a call fails, and the caller drops the pool entry either
  way, so there is no state left to corrupt."
  [entry]
  (when-let [s (:session entry)]
    (try
      (ur/stop-repl! s)
      (catch Exception _ nil))))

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
                   (close-entry! e)
                   (swap! pool dissoc (:key e))))))))

(defn- start-entry!
  "Spawn a warm process for key `k` and register it. Returns the raw session map."
  [k opts]
  (let [s (ur/start-repl! (cond-> {}
                            (:dir opts) (assoc :dir (str (:dir opts)))
                            (:bin opts) (assoc :bin (str (:bin opts)))
                            (:timeout-ms opts) (assoc :timeout-ms (long (:timeout-ms opts)))))]
    (when (:ok? s)
      (swap! pool assoc k {:key k
                           :session s
                           :bin (:bin s)
                           :created-at (now)
                           :last-used (now)
                           :forms 0})
      (evict-overflow! k))
    s))

(defn- acquire!
  "Return `{:entry e :restarted? bool}`, or `{:start-failure m :restarted? true}`.
  A session idle past `:idle-ms`, or whose process died, is replaced - and the
  caller is told, so a fresh process is never mistaken for a continuing one."
  [opts]
  (let [k (session-key opts)
        idle-ms (long (or (:idle-ms opts) default-idle-ms))]
    (locking pool-lock
      (let [entry (get @pool k)
            idle (when entry (- (now) (:last-used entry)))]
        (if (and entry (not (dead-entry? entry)) (not (pos? (- idle idle-ms))))
          {:entry entry :restarted? false}
          (do
            (when entry (close-entry! entry))
            (swap! pool dissoc k)
            (let [s (start-entry! k opts)]
              (if (:ok? s)
                {:entry (get @pool k) :restarted? true}
                {:start-failure s :restarted? true}))))))))

(def ^:private record-defaults
  {:kind "" :output "" :type "" :hash "" :error ""})

(defn- stamp
  "Attach the caller's index and source line to a receipt."
  [i line record]
  (merge record {:n i :input line}))

(defn- received
  "Receipt for a line the REPL answered, normalising missing keys and adding :ok?."
  [i line parsed]
  (let [record (merge record-defaults (dissoc parsed :result :engine :ok?))]
    (stamp i line (assoc record :ok? (boolean (:ok record))))))

(defn- not-sent
  "Receipt for a line deliberately never sent, naming the depth that refused it."
  [i line {:keys [depth mode]}]
  (stamp i line
         (merge record-defaults
                {:ok false
                 :ok? false
                 :kind "not-sent"
                 :skipped? true
                 :error (str "unbalanced form (depth " depth ", mode " (name mode)
                             ") not sent: the REPL would swallow this line and "
                             "every later one until EOF")})))

(defn- not-run
  "Receipt for a line skipped because the session had already been destroyed."
  [i line at]
  (stamp i line
         (merge record-defaults
                {:ok false
                 :ok? false
                 :kind "not-run"
                 :not-run? true
                 :error (str "session destroyed after the reply failed at line "
                             at "; this line was never sent")})))

(defn- lost-session
  "Receipt for the line whose reply never arrived. It may still be sitting in the
  pipe, so this voids the rest of the batch instead of guessing."
  [i line r]
  (stamp i line
         (merge record-defaults
                {:ok false
                 :ok? false
                 :kind (if (= :timeout (:error r)) "timeout" "no-response")
                 :poisoned? true
                 :error (str "lost the REPL reply: "
                             (or (:err r) (:error r) "unknown"))})))

(defn- run-line!
  "Send one line, or explain why it was not sent. Returns
  `{:record m :lost? bool :sent? bool}`."
  [entry opts i line]
  (if-not (sendable? line)
    {:record (not-sent i line (form-depth line)) :lost? false :sent? false}
    (let [r (ur/send-line! (:session entry) line (select-keys opts [:timeout-ms]))]
      (if (contains? lost-replies (:error r))
        {:record (lost-session i line r) :lost? true :sent? false}
        {:record (received i line (:result r)) :lost? false :sent? true}))))

(defn- fold-line
  "One batch step: send, record, and retire the session if the reply was lost.
  A poisoned batch stops sending immediately; its tail gets explicit receipts."
  [k entry opts acc [i line]]
  (if (:poisoned? acc)
    (update acc :results conj (not-run i line (:stopped-at acc)))
    (let [{:keys [record lost? sent?]} (run-line! entry opts i line)]
      (when sent?
        (swap! pool update-in [k :forms] (fnil inc 0))
        (swap! pool assoc-in [k :last-used] (now)))
      (when lost?
        (close-entry! entry)
        (swap! pool dissoc k))
      (-> acc
          (update :results conj record)
          (assoc :poisoned? lost?)
          (assoc :stopped-at (if lost? i (:stopped-at acc)))))))

(defn- start-failure-result
  "Uniform shape when no process could be started at all."
  [failure]
  {:ok? false
   :all-ok? false
   :engine :bloodunison
   :sticky? true
   :restarted? true
   :poisoned? false
   :results []
   :err (:err failure)
   :error (:error failure)
   :bin (:bin failure)})

(defn eval!
  "Evaluate `lines` in the sticky session for `(:dir opts)`, one receipt per input
  line. Every native record gains `:n` and `:input`; unbalanced lines are refused
  (`:skipped?`) and a lost reply destroys the session (`:poisoned?`), marking the
  remaining lines `:not-run?`.

  `:ok?` means the LANE worked - a rejected form is still a real verdict. Read
  `:all-ok?` for whether every form was accepted, and `:restarted?` before
  trusting that an earlier `define` is still in scope."
  ([lines] (eval! lines {}))
  ([lines opts]
   (let [opts (or opts {})
         {:keys [entry restarted? start-failure]} (acquire! opts)]
     (if start-failure
       (start-failure-result start-failure)
       (let [k (:key entry)
             lines (mapv str (or lines []))
             steps (map-indexed vector lines)
             acc (reduce (partial fold-line k entry opts)
                         {:results [] :poisoned? false :stopped-at nil}
                         steps)
             results (vec (:results acc))
             poisoned? (boolean (:poisoned? acc))]
         {:ok? (boolean (and (seq results) (not poisoned?)))
          :all-ok? (boolean (and (seq results) (every? :ok results)))
          :engine :bloodunison
          :sticky? true
          :restarted? restarted?
          :poisoned? poisoned?
          :session k
          :bin (:bin entry)
          :results results})))))

(defn command!
  "Send one REPL meta line (`:vars`, `:reset`, `:undo`, `:test [prefix]`,
  `:save <path>`, `:open <path>`) and return its receipt. Never send `:quit` from
  here: it ends the stream and voids every line after it."
  ([line] (command! line {}))
  ([line opts]
   (first (:results (eval! [line] opts)))))

(defn sessions
  "Live pooled sessions, least-idle first: `{:key :bin :forms :idle-ms}`."
  []
  (->> (vals @pool)
       (remove dead-entry?)
       (map (fn [e] {:key (:key e)
                     :bin (:bin e)
                     :forms (:forms e)
                     :idle-ms (- (now) (:last-used e))}))
       (sort-by :idle-ms)
       vec))

(defn stop!
  "Destroy the session for `(:dir opts)`. Idempotent."
  [opts]
  (let [k (session-key opts)]
    (locking pool-lock
      (if-let [entry (get @pool k)]
        (do
          (close-entry! entry)
          (swap! pool dissoc k)
          {:ok? true :engine :bloodunison :stopped? true :key k})
        {:ok? true
         :engine :bloodunison
         :stopped? true
         :already-stopped? true
         :key k}))))

(defn stop-all!
  "Destroy every pooled session. Idempotent; used by tests and shutdown."
  []
  (locking pool-lock
    (let [entries (vals @pool)]
      (run! (fn [e]
              (close-entry! e)
              (swap! pool dissoc (:key e)))
            entries)
      {:ok? true :engine :bloodunison :stopped (count entries)})))
