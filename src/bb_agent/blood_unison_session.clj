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

  Framing (`bloodunison` >= 0.2.3): every non-blank line goes out as
  a JSON object carrying keys `id` (our token) and `expr` (the line), matched by that token, never
  on pipe position. Native resync means an unbalanced line now returns
  `kind` `incomplete` against its own id and the session survives, so the
  client-side refusal this ns used to perform is gone.

  Two hazards remain, and both end in `:poisoned?` plus a destroyed session:
  - a reply that never arrives (timeout or EOF) may still be queued in the pipe;
  - a reply carrying the wrong id, or none, means the pipe is no longer ours.
  Blank lines are never sent plain: the REPL answers them with nothing, which is
  indistinguishable from a dead pipe, so they get a `kind` `blank` receipt.

  Invariant: one receipt per input line, always, carrying `:n` and `:input`. No
  caller can mistake a line that never ran for a line that passed."
  (:require [bb-agent.blood-unison-repl :as ur]
            [cheshire.core :as json]
            [clojure.string :as str])
  (:import [java.io File]))

(def default-idle-ms
  "Destroy a pooled session idle for longer than this."
  300000)

(def max-sessions
  "Hard cap on warm native REPL processes held by one Theseus instance."
  4)


(def ^:private id-counter (atom 0))

(defn request-id
  "A token unique to this JVM for one request line. Replies are matched on it, so
  it must never repeat - hence a counter and not a timestamp alone."
  []
  (str "bu-" (swap! id-counter inc) "-" (System/currentTimeMillis)))

(defn frame-request
  "Wrap a REPL line as the tagged NDJSON request `repl --json` understands from
  v0.2.3 on. Pure, so the framing contract is testable without a binary."
  [id line]
  (json/generate-string {:id id :expr (str line)}))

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
  "True when `line` has no unclosed opener and no string left unterminated.
  Diagnostic only since v0.2.3: `eval!` sends unbalanced lines and reads back the
  native `incomplete` verdict rather than refusing them."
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
  {:kind "" :output "" :type "" :hash "" :error "" :stdout "" :stderr ""})

(defn- stamp
  "Attach the caller's index and source line to a receipt."
  [i line record]
  (merge record {:n i :input line}))

(defn- received
  "Receipt for a line the REPL answered, normalising missing keys and adding :ok?."
  [i line parsed]
  (let [record (merge record-defaults (dissoc parsed :result :engine :ok?))]
    (stamp i line (assoc record :ok? (boolean (:ok record))))))

(defn- blank-line
  "Receipt for a blank input line, which is never sent. A plain blank makes the
  REPL silent, so sending one would burn a whole timeout before saying nothing."
  [i line]
  (stamp i line
         (merge record-defaults
                {:ok false
                 :ok? false
                 :kind "blank"
                 :skipped? true
                 :error "blank line not sent: the REPL is silent on blank input"})))

(defn- desync
  "Receipt for a reply that did not carry our request id. An answer from an older
  binary, or a line still queued from a previous batch, means every later read is
  untrustworthy - so the session is voided instead of guessed past."
  [i line id why]
  (stamp i line
         (merge record-defaults
                {:ok false
                 :ok? false
                 :kind "desync"
                 :poisoned? true
                 :error (str "reply did not carry request id " (pr-str id)
                             " - " (or why "protocol desync"))})))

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

(defn- index-by-id
  "Key the replies that arrived by their id, dropping any without one or repeating
  an id already seen. Matching is by id, never by arrival position."
  [records]
  (reduce (fn [m rec]
            (let [gid (:id rec)]
              (if (or (nil? gid) (contains? m gid))
                m
                (assoc m gid rec))))
          {}
          records))

(defn- missing-receipt
  "Receipt for a line that got no reply of its own. A protocol breach is reported
  as a desync against our id; anything else means the pipe stopped answering."
  [i line id res]
  (if (= :desync (:error res))
    (desync i line id (:err res))
    (lost-session i line res)))

(defn- batch-step
  "Fold one input line into the batch accumulator. A blank gets its own unsent
  receipt, an answered line takes the native record matched by id, and the first
  missing reply poisons the batch so its tail is named instead of guessed at."
  [res answers a [i line id]]
  (cond
    (str/blank? line)
    (update a :results conj (blank-line i line))

    (contains? answers id)
    (-> a
        (update :results conj (received i line (get answers id)))
        (update :sent inc))

    (:poisoned? a)
    (update a :results conj (not-run i line (:stopped-at a)))

    :else
    (-> a
        (assoc :poisoned? true :stopped-at i)
        (update :results conj (missing-receipt i line id res)))))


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
  line. Non-blank lines leave as ONE tagged batch and are matched back by `id`,
  never by arrival position; native records gain `:n` and `:input` and carry
  `stdout`/`stderr` through. An unbalanced line returns an `incomplete` verdict
  against its own id and the session keeps running, because the batch always ends
  with a sentinel frame that forces the REPL to resync instead of leaving us
  reading alone until timeout. A lost or mis-id'd reply destroys the session
  (`:poisoned?`) and marks the rest `:not-run?`. Blank lines are never sent
  (`:skipped?`): the REPL answers them with nothing, which is indistinguishable
  from a dead pipe.

  `:ok?` means the LANE worked - a rejected form is still a real verdict. Read
  `:all-ok?` for whether every form was accepted, and `:restarted?` before trusting
  that an earlier `define` is still in scope. Needs `bloodunison` >= 0.2.3: an older
  build answers tagged lines without an id, which this reports as a desync instead
  of inventing a verdict."
  ([lines] (eval! lines {}))
  ([lines opts]
   (let [opts (or opts {})
         {:keys [entry restarted? start-failure]} (acquire! opts)]
     (if start-failure
       (start-failure-result start-failure)
       (let [k (:key entry)
             lines (mapv str (or lines []))
             steps (map-indexed (fn [i l] [i l (request-id)]) lines)
             reqs (mapv (fn [[_ line id]] [id line])
                        (remove (fn [[_ line _]] (str/blank? line)) steps))
             res (if (empty? reqs)
                   {:ok? true :results []}
                   (ur/send-lines! (:session entry) reqs
                                   (select-keys opts [:timeout-ms])))
             answers (index-by-id (:results res))
             acc (reduce (partial batch-step res answers)
                         {:results [] :poisoned? false :stopped-at nil :sent 0}
                         steps)]
         (when (pos? (:sent acc))
           (swap! pool update-in [k :forms] (fnil + 0) (:sent acc))
           (swap! pool assoc-in [k :last-used] (now)))
         (when (:poisoned? acc)
           (close-entry! entry)
           (swap! pool dissoc k))
         (let [results (vec (:results acc))
               poisoned? (boolean (:poisoned? acc))]
           {:ok? (boolean (and (seq results) (not poisoned?)))
            :all-ok? (boolean (and (seq results) (every? :ok results)))
            :engine :bloodunison
            :sticky? true
            :restarted? restarted?
            :poisoned? poisoned?
            :session k
            :bin (:bin entry)
            :results results}))))))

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
